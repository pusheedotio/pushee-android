package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Message Center: wire format (against the contract fixture), retries, 401, the unread count, the store. */
class InboxTest {
    private val vars = mapOf(
        "subscriber_id" to SUBSCRIBER,
        "inbox_message_id" to "01jd0000000000000000000001",
        "older_inbox_message_id" to "01jd0000000000000000000000",
        "inbox_notification_id" to "01jc0000000000000000000009",
        "welcome_notification_id" to "01jc0000000000000000000001",
        "inbox_cursor" to "eyJpZCI6IjAxamQifQ==",
    )
    private val messageId = vars.getValue("inbox_message_id")
    private val olderId = vars.getValue("older_inbox_message_id")
    private val inboxPath = "/api/v1/sdk/devices/$SUBSCRIBER/inbox"

    private fun example(method: String, suffix: Regex, status: Int): Exchange =
        Contract.exchanges.firstOrNull { it.method == method && it.path.contains("/inbox") && suffix.containsMatchIn(it.path) && it.status == status }
            ?: error("No inbox example for $method $suffix $status")

    private fun filled(exchange: Exchange): Any? = fill(exchange.response, vars)

    private fun listExample(cursor: Boolean = false) = example("GET", Regex(if (cursor) "inbox\\?.*cursor=" else "inbox\\?limit=1$"), 200)

    private fun <T> failure(result: PusheeResult<T>?): PusheeException = (result as PusheeResult.Failure).error

    // ---- the fixture ----

    @Test
    fun theContractFixtureHasEveryInboxRoute() {
        val routes = Contract.exchanges.filter { it.path.contains("/inbox") }.map { "${it.method} ${it.status}" }.toSet()
        assertTrue(routes.containsAll(listOf("GET 200", "POST 200", "DELETE 204", "DELETE 404", "GET 422")))
    }

    // ---- wire format ----

    @Test
    fun listsAPageExactlyAsTheContractShowsIt() {
        val rig = Rig().start()
        val ex = listExample()
        rig.server.once("/inbox\\?", 200, filled(ex))
        val page = rig.resultOf(rig.engine.inbox.list(limit = 1))!!.getOrNull()!!

        val req = rig.server.of("/inbox").single()
        assertEquals("GET", req.method)
        assertEquals("$BASE_URL${fill(ex.path, vars)}", req.url)
        assertNull(req.body)
        assertEquals(APP_KEY, req.headers["X-Pushee-App-Key"])
        assertEquals(rig.secret(), req.headers["X-Pushee-Device-Secret"])

        val m = page.messages.single()
        assertEquals(messageId, m.id)
        assertEquals(vars["inbox_notification_id"], m.notificationId)
        assertEquals("Your order shipped", m.title)
        assertEquals("Arrives Tuesday", m.body)
        assertNull(m.imageUrl)
        assertEquals("acme://orders/42", m.deepLink)
        assertFalse(m.read)
        assertNull(m.readAt)
        assertEquals("2026-12-06T09:30:00+00:00", m.createdAt)
        assertEquals(vars["inbox_cursor"], page.nextCursor)
        assertEquals(2, page.unreadCount)
    }

    @Test
    fun pagesWithTheOpaqueCursorAndStopsAtNullAndUrlEncodesIt() {
        val rig = Rig().start()
        val ex = listExample(cursor = true)
        rig.server.once("/inbox\\?", 200, filled(ex))
        val page = rig.resultOf(rig.engine.inbox.list(1, vars["inbox_cursor"]))!!.getOrNull()!!
        // `=` is percent-encoded like encodeURIComponent; the server decodes it back.
        assertEquals("$inboxPath?limit=1&cursor=eyJpZCI6IjAxamQifQ%3D%3D", rig.server.of("/inbox").single().path)
        assertNull(page.nextCursor)
        assertEquals(olderId, page.messages.single().id)
        assertNull(page.messages.single().body)
        assertNull(page.messages.single().data)
    }

    @Test
    fun sendsTheDefaultLimitAndUnreadOnly() {
        val rig = Rig().start()
        rig.server.once("/inbox\\?", 200, mapOf("data" to emptyList<Any>(), "next_cursor" to null, "unread_count" to 0))
        rig.server.once("/inbox\\?", 200, mapOf("data" to emptyList<Any>(), "next_cursor" to null, "unread_count" to 0))
        rig.resultOf(rig.engine.inbox.list())
        rig.resultOf(rig.engine.inbox.list(unreadOnly = true))
        assertEquals(listOf("$inboxPath?limit=20", "$inboxPath?limit=20&unread=1"), rig.server.of("/inbox").map { it.path })
    }

    @Test
    fun marksReadAndUnreadReadsTheCountMarksAllReadAndDeletesPerTheContract() {
        val rig = Rig().start()
        val inbox = rig.engine.inbox
        rig.server.once("/read$", 200, filled(example("POST", Regex("/read$"), 200)))
        val read = rig.resultOf(inbox.markRead(messageId))!!.getOrNull()!!
        assertTrue(read.read)
        assertEquals("2026-12-06T09:31:00+00:00", read.readAt)

        rig.server.once("/unread$", 200, filled(example("POST", Regex("/unread$"), 200)))
        assertFalse(rig.resultOf(inbox.markUnread(messageId))!!.getOrNull()!!.read)

        rig.server.once("/unread-count$", 200, filled(example("GET", Regex("/unread-count$"), 200)))
        assertEquals(1, rig.resultOf(inbox.unreadCount())!!.getOrNull())

        rig.server.once("/read-all$", 200, filled(example("POST", Regex("/read-all$"), 200)))
        assertEquals(Unit, rig.resultOf(inbox.markAllRead())!!.getOrNull())
        assertEquals(0, inbox.currentUnreadCount)

        rig.server.once("/inbox/[^/]+$", 204)
        assertEquals(Unit, rig.resultOf(inbox.delete(olderId))!!.getOrNull())

        val calls = rig.server.of("/inbox").map { "${it.method} ${it.path.removePrefix(inboxPath)}" }
        assertEquals(
            listOf("POST /$messageId/read", "POST /$messageId/unread", "GET /unread-count", "POST /read-all", "DELETE /$olderId"),
            calls,
        )
        rig.server.of("/inbox").forEach {
            assertNull(it.body)
            assertEquals(rig.secret(), it.headers["X-Pushee-Device-Secret"])
        }
    }

    @Test
    fun treatsA404OnDeleteAsSuccessButFailsA404OnRead() {
        val rig = Rig().start()
        val notFound = filled(example("DELETE", Regex("/inbox/"), 404))
        rig.server.once("/inbox/[^/]+$", 404, notFound)
        assertTrue(rig.resultOf(rig.engine.inbox.delete(olderId)) is PusheeResult.Success)
        rig.server.once("/read$", 404, notFound)
        val error = failure(rig.resultOf(rig.engine.inbox.markRead(olderId)))
        assertEquals(PusheeErrorCode.REQUEST_FAILED, error.code)
        assertEquals(404, error.status)
    }

    @Test
    fun failsA422WithItsFieldNamesAndDoesNotRetryIt() {
        val rig = Rig().start()
        val ex = example("GET", Regex("limit=100"), 422)
        rig.server.once("/inbox\\?", 422, ex.response)
        // The SDK checks the limit itself, so a 422 needs another reason; the answer is what counts.
        val error = failure(rig.resultOf(rig.engine.inbox.list(limit = 50)))
        assertEquals(422, error.status)
        assertEquals(listOf("limit"), error.fields)
        rig.scheduler.advance(10 * 60_000)
        assertEquals(1, rig.server.of("/inbox").size)
    }

    @Test
    fun checksArgumentsLocallyAndSendsNothingForInvalidOnes() {
        val rig = Rig().start()
        val inbox = rig.engine.inbox
        val tasks = listOf(
            inbox.list(limit = 0),
            inbox.list(limit = 51),
            inbox.list(cursor = ""),
            inbox.list(cursor = "x".repeat(1025)),
            inbox.markRead(""),
            inbox.markUnread("x".repeat(65)),
            inbox.delete(""),
        )
        tasks.forEach { assertEquals(PusheeErrorCode.INVALID_ARGUMENT, failure(rig.resultOf(it)).code) }
        assertTrue(rig.server.of("/inbox").isEmpty())
    }

    @Test
    fun urlEncodesMessageIds() {
        val rig = Rig().start()
        rig.server.once("/read$", 404, mapOf("message" to "Not found."))
        rig.resultOf(rig.engine.inbox.markRead("a/b c"))
        assertEquals("$inboxPath/a%2Fb%20c/read", rig.server.of("/inbox").single().path)
    }

    @Test
    fun dropsMalformedEntriesAndNonHttpsImages() {
        val rig = Rig().start()
        val good = (filled(listExample()) as Map<*, *>)["data"] as List<*>
        val http = (good[0] as Map<*, *>).toMutableMap().apply { put("id", "b"); put("image_url", "http://cdn.example.com/a.png") }
        val https = (good[0] as Map<*, *>).toMutableMap().apply { put("id", "c"); put("image_url", "https://cdn.example.com/a.png") }
        val body = mapOf("data" to listOf(good[0], mapOf("id" to "x"), "nope", http, https), "next_cursor" to null, "unread_count" to 3)
        rig.server.once("/inbox\\?", 200, body)
        val page = rig.resultOf(rig.engine.inbox.list())!!.getOrNull()!!
        assertEquals(listOf(messageId, "b", "c"), page.messages.map { it.id })
        assertNull(page.messages[1].imageUrl)
        assertEquals("https://cdn.example.com/a.png", page.messages[2].imageUrl)
    }

    @Test
    fun anUnexpectedBodyFails() {
        val rig = Rig().start()
        rig.server.once("/inbox\\?", 200, mapOf("data" to "no"))
        assertEquals("Unexpected inbox response.", failure(rig.resultOf(rig.engine.inbox.list())).message)
    }

    @Test
    fun failsBeforeStartAndWithoutConsent() {
        val idle = Rig()
        assertEquals(PusheeErrorCode.NOT_INITIALIZED, failure(idle.resultOf(idle.engine.inbox.list())).code)
        val rig = Rig(consentRequired = true).start()
        assertEquals(PusheeErrorCode.CONSENT_REQUIRED, failure(rig.resultOf(rig.engine.inbox.list())).code)
        assertTrue(rig.server.requests.isEmpty())
    }

    // ---- retries and 401 ----

    @Test
    fun retriesA5xxWithBackoffAndSucceeds() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 503)
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 4))
        val task = rig.engine.inbox.unreadCount()
        rig.settle()
        assertFalse(task.isComplete)
        rig.scheduler.advance(500) // attempt 0: 0.5-1 s (random 0)
        assertEquals(4, rig.resultOf(task)!!.getOrNull())
        assertEquals(2, rig.server.of("/unread-count").size)
    }

    @Test
    fun honoursRetryAfterOnA429() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 429, mapOf("message" to "Too Many Attempts."), mapOf("retry-after" to "5"))
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 1))
        val task = rig.engine.inbox.unreadCount()
        rig.scheduler.advance(5_000)
        assertFalse(task.isComplete)
        rig.scheduler.advance(500)
        assertEquals(1, rig.resultOf(task)!!.getOrNull())
    }

    @Test
    fun givesUpAfterThreeAttemptsOnNetworkErrors() {
        val rig = Rig().start()
        repeat(5) { rig.server.onceNetworkError("/unread-count$") }
        val task = rig.engine.inbox.unreadCount()
        rig.scheduler.advance(60_000)
        val error = failure(rig.resultOf(task))
        assertEquals(PusheeErrorCode.REQUEST_FAILED, error.code)
        assertNull(error.status)
        assertEquals(PusheeEngine.INBOX_MAX_ATTEMPTS, rig.server.of("/unread-count").size)
    }

    @Test
    fun failsAtOnceWhenRetryAfterIsTooLongForAScreen() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 429, null, mapOf("retry-after" to "120"))
        assertEquals(429, failure(rig.resultOf(rig.engine.inbox.unreadCount())).status)
        assertEquals(1, rig.server.of("/unread-count").size)
    }

    @Test
    fun registersAgainOnceAfterA401AndRepeatsTheCall() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 401, mapOf("message" to "Unauthenticated."))
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 2))
        assertEquals(2, rig.resultOf(rig.engine.inbox.unreadCount())!!.getOrNull())
        assertEquals(2, rig.server.of("^/api/v1/sdk/devices$").size)
        assertEquals(2, rig.server.of("/unread-count").size)
    }

    @Test
    fun givesUpOnASecond401() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 401, mapOf("message" to "Unauthenticated."))
        rig.server.once("/unread-count$", 401, mapOf("message" to "Unauthenticated."))
        assertEquals(PusheeErrorCode.UNAUTHENTICATED, failure(rig.resultOf(rig.engine.inbox.unreadCount())).code)
        assertEquals(2, rig.server.of("/unread-count").size)
    }

    @Test
    fun waitsForTheFirstRegistrationThenCallsWithTheSubscriberId() {
        val rig = Rig()
        rig.platform.token = null
        rig.start()
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 3))
        val task = rig.engine.inbox.unreadCount()
        rig.settle()
        assertFalse(task.isComplete)
        assertTrue(rig.server.of("/inbox").isEmpty())
        rig.engine.onPushToken(ANDROID_TOKEN)
        assertEquals(3, rig.resultOf(task)!!.getOrNull())
        assertEquals("$inboxPath/unread-count", rig.server.of("/inbox").single().path)
    }

    @Test
    fun failsWithNotRegisteredWhenNoRegistrationArrivesInTime() {
        val rig = Rig()
        rig.platform.token = null
        rig.start()
        val task = rig.engine.inbox.unreadCount()
        rig.scheduler.advance(PusheeEngine.INBOX_REGISTRATION_WAIT_MS - 1)
        assertFalse(task.isComplete)
        rig.scheduler.advance(1)
        assertEquals(PusheeErrorCode.NOT_REGISTERED, failure(rig.resultOf(task)).code)
    }

    @Test
    fun failsAtOnceWhenRegistrationFailedForGood() {
        val rig = Rig()
        rig.server.once("^/api/v1/sdk/devices$", 404, mapOf("message" to "Not found."))
        rig.start()
        val error = failure(rig.resultOf(rig.engine.inbox.unreadCount()))
        assertEquals(404, error.status)
        assertTrue(rig.server.of("/inbox").isEmpty())
    }

    @Test
    fun neverLogsTheSecretMessageIdsOrContent() {
        val rig = Rig().start()
        rig.server.once("/inbox\\?", 200, filled(listExample()))
        rig.server.once("/read$", 404, mapOf("message" to "Not found."))
        rig.server.once("/unread$", 422, mapOf("message" to "x", "errors" to mapOf("message" to listOf("x"))))
        rig.server.once("/unread-count$", 200, mapOf("data" to "unexpected"))
        repeat(3) { rig.server.onceNetworkError("/read-all$") }
        rig.resultOf(rig.engine.inbox.list())
        rig.resultOf(rig.engine.inbox.markRead(messageId))
        rig.resultOf(rig.engine.inbox.markUnread(messageId))
        rig.resultOf(rig.engine.inbox.unreadCount())
        rig.engine.inbox.markAllRead()
        rig.scheduler.advance(60_000)
        val all = rig.logs.joinToString("\n") { it.second }
        listOf(rig.secret(), messageId, "Your order shipped", "Arrives Tuesday", "acme://", APP_KEY).forEach {
            assertFalse("log contains $it", all.contains(it))
        }
    }

    // ---- the observable unread count ----

    @Test
    fun tellsListenersTheCountFromListsAndReadAllAndRefreshesAfterARead() {
        val rig = Rig().start()
        val seen = ArrayList<Int>()
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 2)) // the first listener fetches
        rig.engine.inbox.addUnreadCountListener { seen.add(it) }
        rig.settle()
        rig.server.once("/inbox\\?", 200, (filled(listExample()) as Map<*, *>) + ("unread_count" to 5))
        rig.resultOf(rig.engine.inbox.list())
        rig.server.once("/read$", 200, filled(example("POST", Regex("/read$"), 200)))
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 4))
        rig.resultOf(rig.engine.inbox.markRead(messageId))
        rig.server.once("/read-all$", 200, mapOf("unread_count" to 0))
        rig.resultOf(rig.engine.inbox.markAllRead())
        assertEquals(listOf(2, 5, 4, 0), seen)
        assertEquals(0, rig.engine.inbox.currentUnreadCount)
    }

    @Test
    fun sendsTheCurrentValueToANewListenerAndStopsAfterRemove() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 7))
        rig.resultOf(rig.engine.inbox.unreadCount())
        val seen = ArrayList<Int>()
        val sub = rig.engine.inbox.addUnreadCountListener { seen.add(it) }
        rig.settle()
        assertEquals(listOf(7), seen)
        assertEquals(1, rig.server.of("/inbox").size) // known: no extra fetch
        sub.remove()
        rig.server.once("/unread-count$", 200, mapOf("unread_count" to 1))
        rig.resultOf(rig.engine.inbox.unreadCount())
        assertEquals(listOf(7), seen)
    }

    @Test
    fun refreshesOnForegroundAndWhenAPusheePushArrivesOnlyWhileSomeoneListens() {
        val rig = Rig().start()
        rig.engine.onForeground()
        rig.settle()
        assertTrue(rig.server.of("/inbox").isEmpty())

        rig.engine.inbox.addUnreadCountListener { }
        rig.settle()
        assertEquals(1, rig.server.of("/unread-count").size)
        rig.engine.onForeground()
        rig.settle()
        assertEquals(2, rig.server.of("/unread-count").size)
        rig.engine.handleReceived(Payload.parse(mapOf("pushee_id" to "01jc0000000000000000000009")))
        rig.settle()
        assertEquals(3, rig.server.of("/unread-count").size)
        rig.engine.handleReceived(Payload.parse(mapOf("other" to "push")))
        rig.settle()
        assertEquals(3, rig.server.of("/unread-count").size)
    }

    @Test
    fun coalescesRefreshesThatOverlap() {
        val rig = Rig().start()
        rig.engine.inbox.addUnreadCountListener { } // the first fetch
        repeat(5) { rig.engine.inbox.refreshUnreadCount() }
        rig.settle()
        assertEquals(2, rig.server.of("/unread-count").size)
    }

    @Test
    fun aRefreshThatFailsIsIgnored() {
        val rig = Rig().start()
        rig.server.once("/unread-count$", 404, mapOf("message" to "Not found."))
        val seen = ArrayList<Int>()
        rig.engine.inbox.addUnreadCountListener { seen.add(it) }
        rig.settle()
        assertTrue(seen.isEmpty())
        assertNull(rig.engine.inbox.currentUnreadCount)
        rig.engine.onForeground()
        rig.settle()
        assertEquals(2, rig.server.of("/unread-count").size)
    }

    // ---- units ----

    @Test
    fun parsesAndFormatsTimestamps() {
        val at = InboxWire.parseTimestamp("2026-12-06T09:30:00+00:00")!!
        assertEquals(at, InboxWire.parseTimestamp("2026-12-06T09:30:00Z"))
        assertEquals(at, InboxWire.parseTimestamp("2026-12-06T10:30:00+01:00"))
        assertEquals(at, InboxWire.parseTimestamp("2026-12-06T04:00:00-0530"))
        assertEquals(at + 120, InboxWire.parseTimestamp("2026-12-06T09:30:00.12Z"))
        assertEquals("2026-12-06T09:30:00+00:00", InboxWire.formatTimestamp(at))
        assertNull(InboxWire.parseTimestamp("yesterday"))
        assertNull(InboxWire.parseTimestamp("2026-02-31T00:00:00Z"))
        assertNull(InboxWire.parseTimestamp(null))
        assertEquals(at, PusheeInboxMessage("a", "n", "t", null, null, null, false, null, "2026-12-06T09:30:00+00:00").createdAtMillis)
    }

    @Test
    fun parsesTheUnreadCountStrictly() {
        assertEquals(3, InboxWire.parseUnreadCount(mapOf("unread_count" to 3L)))
        assertEquals(3, InboxWire.parseUnreadCount(mapOf("unread_count" to 3.0)))
        assertNull(InboxWire.parseUnreadCount(mapOf("unread_count" to -1L)))
        assertNull(InboxWire.parseUnreadCount(mapOf("unread_count" to 1.5)))
        assertNull(InboxWire.parseUnreadCount(mapOf("unread_count" to "3")))
        assertNull(InboxWire.parseUnreadCount(null))
    }

    // ---- PusheeInboxStore ----

    private fun msg(id: String, read: Boolean = false) =
        PusheeInboxMessage(id, "n-$id", "Title $id", null, null, null, read, if (read) "2026-12-06T09:31:00+00:00" else null, "2026-12-06T09:30:00+00:00")

    /** A [PusheeInbox] whose answers the test hands out one by one. */
    private class FakeInbox(val callbacks: java.util.concurrent.Executor = DirectExecutor) : PusheeInbox {
        val lists = ArrayList<Triple<Int, String?, Boolean>>()
        val listTasks = ArrayList<PusheeTask<PusheeInboxPage>>()
        val markTasks = ArrayList<Pair<String, PusheeTask<PusheeInboxMessage>>>()
        val readAllTasks = ArrayList<PusheeTask<Unit>>()
        val deleteTasks = ArrayList<Pair<String, PusheeTask<Unit>>>()

        override fun list(limit: Int, cursor: String?, unreadOnly: Boolean): PusheeTask<PusheeInboxPage> {
            lists.add(Triple(limit, cursor, unreadOnly))
            return PusheeTask<PusheeInboxPage>(callbacks).also { listTasks.add(it) }
        }

        override fun unreadCount(): PusheeTask<Int> = PusheeTask(DirectExecutor)
        override fun markRead(messageId: String) = PusheeTask<PusheeInboxMessage>(DirectExecutor).also { markTasks.add("read $messageId" to it) }
        override fun markUnread(messageId: String) = PusheeTask<PusheeInboxMessage>(DirectExecutor).also { markTasks.add("unread $messageId" to it) }
        override fun markAllRead() = PusheeTask<Unit>(DirectExecutor).also { readAllTasks.add(it) }
        override fun delete(messageId: String) = PusheeTask<Unit>(DirectExecutor).also { deleteTasks.add(messageId to it) }
        override val currentUnreadCount: Int? = null
        override fun addUnreadCountListener(listener: InboxUnreadCountListener) = PusheeSubscription { }
        override fun refreshUnreadCount() {}
    }

    private val error500 = PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with 500.", 500)
    private val error404 = PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with 404.", 404)

    private fun loaded(vararg messages: PusheeInboxMessage, unread: Int = messages.count { !it.read }, cursor: String? = null): Pair<FakeInbox, PusheeInboxStore> {
        val api = FakeInbox()
        val store = PusheeInboxStore(api, clock = { InboxWire.parseTimestamp("2025-12-06T09:31:00Z")!! })
        store.refresh()
        api.listTasks.last().succeed(PusheeInboxPage(messages.toList(), cursor, unread))
        return api to store
    }

    @Test
    fun storeLoadsTheFirstPageThenOlderPagesUntilTheCursorRunsOut() {
        val api = FakeInbox()
        val store = PusheeInboxStore(api, pageSize = 2)
        val statuses = ArrayList<PusheeInboxStatus>()
        store.subscribe { statuses.add(it.status) }
        store.refresh()
        assertEquals(PusheeInboxStatus.LOADING, store.state.status)
        api.listTasks[0].succeed(PusheeInboxPage(listOf(msg("a"), msg("b")), "c1", 3))
        assertTrue(store.state.hasMore)
        store.loadMore()
        assertEquals(PusheeInboxStatus.LOADING_MORE, store.state.status)
        api.listTasks[1].succeed(PusheeInboxPage(listOf(msg("c")), null, 3))
        assertEquals(listOf("a", "b", "c"), store.state.messages.map { it.id })
        assertFalse(store.state.hasMore)
        store.loadMore()
        assertEquals(listOf(Triple(2, null, false), Triple(2, "c1", false)), api.lists)
        assertEquals(listOf(PusheeInboxStatus.LOADING, PusheeInboxStatus.READY, PusheeInboxStatus.LOADING_MORE, PusheeInboxStatus.READY), statuses)
    }

    @Test
    fun storeDeliversStateChangesOnTheTasksCallbackExecutorNotTheWorkerThread() {
        // On Android the callback executor is the main thread; a view rendering the state must never
        // be called from the SDK worker that completes the request.
        var onCallbackExecutor = false
        val api = FakeInbox { command -> onCallbackExecutor = true; try { command.run() } finally { onCallbackExecutor = false } }
        val store = PusheeInboxStore(api)
        val seen = ArrayList<Pair<PusheeInboxStatus, Boolean>>()
        store.subscribe { seen.add(it.status to onCallbackExecutor) }
        store.refresh()
        api.listTasks.single().succeed(PusheeInboxPage(listOf(msg("a")), null, 1))
        assertEquals(PusheeInboxStatus.READY to true, seen.last())
    }

    @Test
    fun storeAsksForUnreadOnlyWhenToldTo() {
        val api = FakeInbox()
        PusheeInboxStore(api, unreadOnly = true).refresh()
        assertEquals(Triple(20, null, true), api.lists.single())
    }

    @Test
    fun storeDoesNotLoadMoreWhileLoadingAndDropsStalePages() {
        val (api, store) = loaded(msg("a"), cursor = "c1")
        store.loadMore()
        store.loadMore()
        assertEquals(2, api.lists.size)
        store.refresh() // makes the older page stale
        assertEquals(PusheeInboxStatus.REFRESHING, store.state.status)
        api.listTasks[1].succeed(PusheeInboxPage(listOf(msg("old")), null, 1))
        assertEquals(listOf("a"), store.state.messages.map { it.id })
        api.listTasks[2].succeed(PusheeInboxPage(listOf(msg("new"), msg("a")), "c2", 2))
        assertEquals(listOf("new", "a"), store.state.messages.map { it.id })
    }

    @Test
    fun storeDedupesAMessageThatMovedBetweenPages() {
        val (api, store) = loaded(msg("a"), msg("b"), cursor = "c1")
        store.loadMore()
        api.listTasks[1].succeed(PusheeInboxPage(listOf(msg("b"), msg("c")), null, 3))
        assertEquals(listOf("a", "b", "c"), store.state.messages.map { it.id })
    }

    @Test
    fun storeShowsTheErrorStateOnAFailedFirstLoadAndRecoversOnRetry() {
        val api = FakeInbox()
        val store = PusheeInboxStore(api)
        store.refresh()
        api.listTasks[0].fail(error500)
        assertEquals(PusheeInboxStatus.ERROR, store.state.status)
        assertEquals(error500, store.state.error)
        store.refresh()
        assertNull(store.state.error)
        api.listTasks[1].succeed(PusheeInboxPage(listOf(msg("a")), null, 1))
        assertEquals(PusheeInboxStatus.READY, store.state.status)
    }

    @Test
    fun storeKeepsTheLoadedMessagesWhenAnOlderPageFails() {
        val (api, store) = loaded(msg("a"), cursor = "c1")
        store.loadMore()
        api.listTasks[1].fail(error500)
        assertEquals(PusheeInboxStatus.READY, store.state.status)
        assertEquals(listOf("a"), store.state.messages.map { it.id })
        store.loadMore()
        assertEquals(3, api.lists.size)
    }

    @Test
    fun storeMarksReadOptimisticallyAndKeepsTheServerVersion() {
        val (api, store) = loaded(msg("a"), msg("b"))
        var result: PusheeResult<PusheeInboxMessage?>? = null
        store.markRead("a").onComplete(DirectExecutor) { result = it }
        assertTrue(store.state.messages[0].read)
        assertEquals("2025-12-06T09:31:00+00:00", store.state.messages[0].readAt)
        assertEquals(1, store.state.unreadCount)
        val server = msg("a", read = true)
        api.markTasks.single().second.succeed(server)
        assertEquals(server, store.state.messages[0])
        assertEquals(server, result!!.getOrNull())
    }

    @Test
    fun storeRollsAFailedReadBack() {
        val (api, store) = loaded(msg("a"))
        var result: PusheeResult<PusheeInboxMessage?>? = null
        store.markRead("a").onComplete(DirectExecutor) { result = it }
        api.markTasks.single().second.fail(error500)
        assertFalse(store.state.messages[0].read)
        assertEquals(1, store.state.unreadCount)
        assertEquals(error500, result!!.errorOrNull())
    }

    @Test
    fun storeRemovesAMessageTheServerNoLongerHas() {
        val (api, store) = loaded(msg("a"), msg("b"))
        var result: PusheeResult<PusheeInboxMessage?>? = null
        store.markRead("a").onComplete(DirectExecutor) { result = it }
        api.markTasks.single().second.fail(error404)
        assertEquals(listOf("b"), store.state.messages.map { it.id })
        assertEquals(1, store.state.unreadCount)
        assertTrue(result is PusheeResult.Success && result!!.getOrNull() == null)
    }

    @Test
    fun storeMarksUnreadAndMarksAllReadWithRollback() {
        val (api, store) = loaded(msg("a", read = true), msg("b"))
        store.markUnread("a")
        assertFalse(store.state.messages[0].read)
        assertNull(store.state.messages[0].readAt)
        assertEquals(2, store.state.unreadCount)
        api.markTasks.single().second.succeed(msg("a"))

        store.markAllRead()
        assertTrue(store.state.messages.all { it.read })
        assertEquals(0, store.state.unreadCount)
        api.readAllTasks.single().fail(error500)
        assertEquals(listOf(false, false), store.state.messages.map { it.read })
        assertEquals(2, store.state.unreadCount)
    }

    @Test
    fun storeDeletesOptimisticallyAndPutsTheMessageBackWhereItWas() {
        val (api, store) = loaded(msg("a"), msg("b"), msg("c", read = true))
        store.delete("b")
        assertEquals(listOf("a", "c"), store.state.messages.map { it.id })
        assertEquals(1, store.state.unreadCount)
        api.deleteTasks.single().second.fail(error500)
        assertEquals(listOf("a", "b", "c"), store.state.messages.map { it.id })
        assertEquals(2, store.state.unreadCount)

        store.delete("c")
        api.deleteTasks[1].second.succeed(Unit)
        assertEquals(listOf("a", "b"), store.state.messages.map { it.id })
        assertEquals(2, store.state.unreadCount)
    }

    @Test
    fun storeReloadsWhenTheUnreadCountChangedElsewhere() {
        val (api, store) = loaded(msg("a"))
        store.syncUnreadCount(1)
        assertEquals(1, api.lists.size)
        store.syncUnreadCount(3)
        assertEquals(2, api.lists.size)
        assertNotNull(store.state.unreadCount)
    }
}
