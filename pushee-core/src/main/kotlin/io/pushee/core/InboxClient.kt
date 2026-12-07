package io.pushee.core

import java.util.concurrent.Executor

/** The end of one inbox call, as [PusheeEngine.inboxRequest] reports it. */
internal sealed class InboxReply {
    class Ok(val status: Int, val body: Any?) : InboxReply()

    /** A final 4xx (404, 422 ...): never retried. */
    class Fail(val status: Int, val fields: List<String>) : InboxReply()

    /** Retries used up, a second 401, no registration, no consent. */
    class Error(val error: PusheeException) : InboxReply()
}

/**
 * [PusheeInbox] on top of the engine: argument checks, parsing, and the observable unread count.
 * Requests, retries, 401 recovery and the wait for registration are the engine's
 * ([PusheeEngine.inboxRequest]); the replies arrive on the engine thread, where the unread count
 * and the refresh coalescing live too. Logs status codes and field names only, never message ids
 * or content.
 */
@OptIn(InternalPusheeApi::class)
internal class EngineInbox(
    private val engine: PusheeEngine,
    private val callbackExecutor: Executor,
    private val log: PusheeLogger,
) : PusheeInbox {
    @Volatile
    private var unread: Int? = null
    private val lock = Any()
    private val listeners = LinkedHashSet<InboxUnreadCountListener>()

    // engine thread
    private var refreshing = false
    private var refreshAgain = false

    override val currentUnreadCount: Int? get() = unread

    override fun list(limit: Int, cursor: String?, unreadOnly: Boolean): PusheeTask<PusheeInboxPage> {
        val query = try {
            InboxWire.listQuery(limit, cursor, unreadOnly)
        } catch (e: PusheeException) {
            return failed(e)
        }
        return call("GET", query, "list") { body -> InboxWire.parsePage(body)?.also { setUnread(it.unreadCount) } }
    }

    override fun unreadCount(): PusheeTask<Int> =
        call("GET", "/unread-count", "unread-count") { body -> InboxWire.parseUnreadCount(body)?.also { setUnread(it) } }

    override fun markRead(messageId: String): PusheeTask<PusheeInboxMessage> = mark(messageId, true)

    override fun markUnread(messageId: String): PusheeTask<PusheeInboxMessage> = mark(messageId, false)

    override fun markAllRead(): PusheeTask<Unit> =
        call("POST", "/read-all", "read-all") { body ->
            setUnread(InboxWire.parseUnreadCount(body) ?: 0)
            Unit
        }

    override fun delete(messageId: String): PusheeTask<Unit> {
        val path = try {
            InboxWire.messagePath(messageId)
        } catch (e: PusheeException) {
            return failed(e)
        }
        return call(
            "DELETE",
            path,
            "delete",
            // 404: unknown, expired or already deleted (on this or another device of the user). Gone either way.
            onFail = { fail -> if (fail.status == 404) Unit.also { refreshUnreadCount() } else null },
        ) {
            refreshUnreadCount()
            Unit
        }
    }

    override fun addUnreadCountListener(listener: InboxUnreadCountListener): PusheeSubscription {
        val first = synchronized(lock) {
            val wasEmpty = listeners.isEmpty()
            listeners.add(listener)
            wasEmpty
        }
        val current = unread
        if (current != null) {
            callbackExecutor.execute { safely { listener.onUnreadCountChanged(current) } }
        } else if (first) {
            // Nothing known yet: fetch it, so a badge shows a number without another call.
            refreshUnreadCount()
        }
        return PusheeSubscription { synchronized(lock) { listeners.remove(listener) } }
    }

    override fun refreshUnreadCount() {
        engine.runOnEngine {
            if (synchronized(lock) { listeners.isEmpty() }) return@runOnEngine
            if (refreshing) {
                refreshAgain = true
                return@runOnEngine
            }
            refreshing = true
            fetchForListeners()
        }
    }

    // ---- engine thread ----

    private fun fetchForListeners() {
        refreshAgain = false
        engine.inboxRequest("GET", "/unread-count") { reply ->
            if (reply is InboxReply.Ok) InboxWire.parseUnreadCount(reply.body)?.let { setUnread(it) }
            if (refreshAgain) fetchForListeners() else refreshing = false
        }
    }

    private fun mark(messageId: String, read: Boolean): PusheeTask<PusheeInboxMessage> {
        val action = if (read) "read" else "unread"
        val path = try {
            InboxWire.messagePath(messageId)
        } catch (e: PusheeException) {
            return failed(e)
        }
        return call("POST", "$path/$action", action) { body ->
            InboxWire.parseMessage(body)?.also { refreshUnreadCount() }
        }
    }

    /**
     * Sends one inbox call; [parse] turns a 2xx body into the result (null: unexpected body),
     * [onFail] may turn a final 4xx into a result (delete's 404).
     */
    private fun <T : Any> call(
        method: String,
        suffix: String,
        what: String,
        onFail: ((InboxReply.Fail) -> T?)? = null,
        parse: (Any?) -> T?,
    ): PusheeTask<T> {
        val task = PusheeTask<T>(callbackExecutor)
        engine.inboxRequest(method, suffix) { reply ->
            when (reply) {
                is InboxReply.Error -> task.fail(reply.error)
                is InboxReply.Ok -> {
                    val value = parse(reply.body)
                    if (value != null) {
                        task.succeed(value)
                    } else {
                        log.error("The inbox $what call answered ${reply.status} with an unexpected body.")
                        task.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Unexpected inbox response.", reply.status))
                    }
                }
                is InboxReply.Fail -> {
                    val value = onFail?.invoke(reply)
                    if (value != null) task.succeed(value) else task.fail(failure(what, reply))
                }
            }
        }
        return task
    }

    private fun failure(what: String, fail: InboxReply.Fail): PusheeException {
        val fields = if (fail.fields.isNotEmpty()) " (fields: ${fail.fields.joinToString()})" else ""
        // A 404 for a message id is expected (deleted on another device, expired); not worth a warning.
        if (fail.status == 404) {
            log.debug("The inbox $what call answered 404: the message is gone.")
        } else {
            log.error("The server rejected an inbox $what call with ${fail.status}$fields; it is not retried.")
        }
        return PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with ${fail.status}.", fail.status, fail.fields)
    }

    private fun setUnread(count: Int) {
        if (count == unread) return
        unread = count
        val targets = synchronized(lock) { ArrayList(listeners) }
        targets.forEach { l -> callbackExecutor.execute { safely { l.onUnreadCountChanged(count) } } }
    }

    private fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            log.error("An inbox listener threw ${e::class.java.simpleName}.")
        }
    }

    private fun <T> failed(e: PusheeException): PusheeTask<T> = PusheeTask.failed(e, callbackExecutor)
}
