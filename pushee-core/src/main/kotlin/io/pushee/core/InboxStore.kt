package io.pushee.core

/** What an inbox screen is doing. */
public enum class PusheeInboxStatus {
    IDLE,

    /** First load, nothing to show yet. */
    LOADING,

    /** Pull-to-refresh with messages on screen. */
    REFRESHING,

    /** The next (older) page. */
    LOADING_MORE,
    READY,

    /** The last load failed (shown as the error state when there are no messages). */
    ERROR,
}

/** The state behind an inbox screen ([PusheeInboxStore]). */
public data class PusheeInboxState(
    /** Newest first, without duplicates. */
    val messages: List<PusheeInboxMessage> = emptyList(),
    /** Unread messages in the whole inbox; null before the first page arrived. */
    val unreadCount: Int? = null,
    val status: PusheeInboxStatus = PusheeInboxStatus.IDLE,
    /** The last error of a load. */
    val error: PusheeException? = null,
    /** Another (older) page exists. */
    val hasMore: Boolean = false,
)

/**
 * The state of an inbox screen without any UI: paging by cursor, refresh, and optimistic read /
 * unread / delete that roll back when the server refuses. A refresh makes the answers of older
 * loads stale (they are dropped), so a slow page never overwrites newer data. `PusheeInboxView`
 * is built on it; use it directly for your own inbox UI.
 *
 * Not thread-safe: call it from one thread (the main thread). The tasks of [inbox] complete on
 * the SDK's callback thread (the main thread on Android), so the state changes there too.
 */
@OptIn(InternalPusheeApi::class)
public class PusheeInboxStore @JvmOverloads constructor(
    private val inbox: PusheeInbox,
    private val pageSize: Int = PusheeInbox.DEFAULT_LIMIT,
    private val unreadOnly: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Called on every state change. */
    public fun interface Listener {
        public fun onStateChanged(state: PusheeInboxState)
    }

    public var state: PusheeInboxState = PusheeInboxState()
        private set

    private var cursor: String? = null
    private var generation = 0
    private val listeners = LinkedHashSet<Listener>()

    public fun subscribe(listener: Listener): PusheeSubscription {
        listeners.add(listener)
        return PusheeSubscription { listeners.remove(listener) }
    }

    /** Loads the first page again (the initial load, pull-to-refresh, the error state's retry). */
    public fun refresh() {
        val gen = ++generation
        val empty = state.messages.isEmpty() && state.unreadCount == null
        set(state.copy(status = if (empty) PusheeInboxStatus.LOADING else PusheeInboxStatus.REFRESHING, error = null))
        inbox.list(pageSize, null, unreadOnly).onComplete(DirectExecutor) { r ->
            if (gen != generation) return@onComplete
            when (r) {
                is PusheeResult.Success -> {
                    cursor = r.value.nextCursor
                    set(
                        state.copy(
                            messages = dedupe(r.value.messages),
                            unreadCount = r.value.unreadCount,
                            status = PusheeInboxStatus.READY,
                            hasMore = r.value.nextCursor != null,
                            error = null,
                        ),
                    )
                }
                is PusheeResult.Failure -> set(state.copy(status = PusheeInboxStatus.ERROR, error = r.error))
            }
        }
    }

    /** Loads the next page (the end of the list came into view); does nothing while loading or on the last page. */
    public fun loadMore() {
        val next = cursor ?: return
        if (state.status != PusheeInboxStatus.READY) return
        val gen = generation
        set(state.copy(status = PusheeInboxStatus.LOADING_MORE))
        inbox.list(pageSize, next, unreadOnly).onComplete(DirectExecutor) { r ->
            if (gen != generation) return@onComplete
            when (r) {
                is PusheeResult.Success -> {
                    cursor = r.value.nextCursor
                    set(
                        state.copy(
                            messages = dedupe(state.messages + r.value.messages),
                            unreadCount = r.value.unreadCount,
                            status = PusheeInboxStatus.READY,
                            hasMore = r.value.nextCursor != null,
                        ),
                    )
                }
                // The loaded messages stay; reaching the end again retries.
                is PusheeResult.Failure -> set(state.copy(status = PusheeInboxStatus.READY, error = r.error))
            }
        }
    }

    /** Marks a message read (optimistically). Completes with the message as the server has it, or null when it is gone. */
    public fun markRead(id: String): PusheeTask<PusheeInboxMessage?> = mark(id, true)

    public fun markUnread(id: String): PusheeTask<PusheeInboxMessage?> = mark(id, false)

    /** Marks everything read (optimistically); restores the previous state when the call fails. */
    public fun markAllRead(): PusheeTask<Unit> {
        val before = state
        val readAt = InboxWire.formatTimestamp(clock())
        set(state.copy(messages = before.messages.map { if (it.read) it else it.copy(read = true, readAt = readAt) }, unreadCount = 0))
        val task = PusheeTask<Unit>(DirectExecutor)
        inbox.markAllRead().onComplete(DirectExecutor) { r ->
            when (r) {
                is PusheeResult.Success -> task.succeed(Unit)
                is PusheeResult.Failure -> {
                    set(state.copy(messages = before.messages, unreadCount = before.unreadCount))
                    task.fail(r.error)
                }
            }
        }
        return task
    }

    /** Removes a message (optimistically); puts it back when the call fails (a 404 is a success). */
    public fun delete(id: String): PusheeTask<Unit> {
        val before = state
        val index = before.messages.indexOfFirst { it.id == id }
        if (index < 0) return inbox.delete(id)
        val removed = before.messages[index]
        set(
            state.copy(
                messages = before.messages.filter { it.id != id },
                unreadCount = before.unreadCount?.let { if (!removed.read) maxOf(0, it - 1) else it },
            ),
        )
        val task = PusheeTask<Unit>(DirectExecutor)
        inbox.delete(id).onComplete(DirectExecutor) { r ->
            when (r) {
                is PusheeResult.Success -> task.succeed(Unit)
                is PusheeResult.Failure -> {
                    // Put it back where it was, unless a refresh brought it back in the meantime.
                    if (state.messages.none { it.id == id }) {
                        val messages = state.messages.toMutableList()
                        messages.add(minOf(index, messages.size), removed)
                        set(state.copy(messages = messages, unreadCount = state.unreadCount?.let { if (!removed.read) it + 1 else it }))
                    }
                    task.fail(r.error)
                }
            }
        }
        return task
    }

    /** The server's unread count changed elsewhere (another device, a new push): reload when it differs. */
    public fun syncUnreadCount(count: Int) {
        if (state.status != PusheeInboxStatus.READY || state.unreadCount == null || count == state.unreadCount) return
        refresh()
    }

    private fun mark(id: String, read: Boolean): PusheeTask<PusheeInboxMessage?> {
        val current = state.messages.firstOrNull { it.id == id }
        val changes = current != null && current.read != read
        if (changes) {
            replace(current!!.copy(read = read, readAt = if (read) InboxWire.formatTimestamp(clock()) else null), if (read) -1 else 1)
        }
        val task = PusheeTask<PusheeInboxMessage?>(DirectExecutor)
        (if (read) inbox.markRead(id) else inbox.markUnread(id)).onComplete(DirectExecutor) { r ->
            when (r) {
                is PusheeResult.Success -> {
                    if (state.messages.any { it.id == id }) replace(r.value, 0)
                    task.succeed(r.value)
                }
                is PusheeResult.Failure -> {
                    if (changes) {
                        state.messages.firstOrNull { it.id == id }?.let { now ->
                            replace(now.copy(read = current!!.read, readAt = current.readAt), if (read) 1 else -1)
                        }
                    }
                    if (r.error.status == 404) {
                        // Deleted on another device or expired: it disappears here too.
                        val now = state.messages.firstOrNull { it.id == id }
                        set(
                            state.copy(
                                messages = state.messages.filter { it.id != id },
                                unreadCount = state.unreadCount?.let { if (now != null && !now.read) maxOf(0, it - 1) else it },
                            ),
                        )
                        task.succeed(null)
                    } else {
                        task.fail(r.error)
                    }
                }
            }
        }
        return task
    }

    private fun replace(message: PusheeInboxMessage, unreadDelta: Int) {
        set(
            state.copy(
                messages = state.messages.map { if (it.id == message.id) message else it },
                unreadCount = state.unreadCount?.let { maxOf(0, it + unreadDelta) },
            ),
        )
    }

    private fun set(next: PusheeInboxState) {
        state = next
        ArrayList(listeners).forEach { l ->
            try {
                l.onStateChanged(next)
            } catch (e: Exception) {
                // a subscriber's error is not the store's
            }
        }
    }

    private fun dedupe(messages: List<PusheeInboxMessage>): List<PusheeInboxMessage> {
        val seen = HashSet<String>()
        return messages.filter { seen.add(it.id) }
    }
}
