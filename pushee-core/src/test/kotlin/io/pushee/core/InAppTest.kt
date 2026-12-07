package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-app messages: lenient decoding, the evaluator, the controller and the wire format. */
class InAppTest {
    // ---- fixtures ----

    private fun message(
        id: String = "m1",
        priority: Int = 0,
        triggers: List<Map<String, Any?>> = listOf(mapOf("type" to "session_start")),
        frequency: Map<String, Any?> = mapOf("type" to "every_session", "hours" to null, "max_times" to null),
        layout: String = "modal",
        buttons: List<Map<String, Any?>> = emptyList(),
        startsAt: String? = null,
        endsAt: String? = null,
        state: Map<String, Any?> = mapOf("shown_count" to 0, "last_shown_at" to null),
    ): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "priority" to priority,
        "triggers" to triggers,
        "frequency" to frequency,
        "starts_at" to startsAt,
        "ends_at" to endsAt,
        "content" to mapOf("layout" to layout, "title" to "Hi", "body" to null, "image_url" to null, "colors" to null, "dark_colors" to null, "buttons" to buttons, "close_button" to true, "dismiss_after_seconds" to null),
        "state" to state,
    )

    private fun button(id: String, action: Map<String, Any?>) = mapOf("id" to id, "label" to id, "style" to "primary", "action" to action)

    private fun decode(json: Map<String, Any?>): InAppMessage = InAppDecoder.message(Json.parse(Json.encode(json)) as Map<*, *>)!!

    class FakeInAppPlatform : InAppPlatform {
        val shown = ArrayList<InAppMessage>()
        var interaction: InAppInteraction? = null
        var canShow = true
        var dismissed = 0
        val opened = ArrayList<String>()
        var permissionRequests = 0
        var lang: String? = "de-AT"

        override fun present(message: InAppMessage, interaction: InAppInteraction, shown: (Boolean) -> Unit) {
            if (canShow) {
                this.shown.add(message)
                this.interaction = interaction
            }
            shown(canShow)
        }

        override fun dismiss() {
            dismissed++
        }

        override fun openUrl(url: String) {
            opened.add(url)
        }

        override fun requestPushPermission() {
            permissionRequests++
        }

        override fun language(): String? = lang
    }

    private class InAppRig(consentRequired: Boolean = false, store: SecureStore = InMemoryStore(), server: FakeServer = FakeServer(), scheduler: ManualScheduler = ManualScheduler()) {
        val rig = Rig(store = store, server = server, scheduler = scheduler, consentRequired = consentRequired)
        val platform = FakeInAppPlatform()
        val iam = PusheeInAppMessages(rig.engine, rig.store, rig.scheduler, platform, DirectExecutor, rig.engine.log)
        val server get() = rig.server
        val scheduler get() = rig.scheduler

        fun start(): InAppRig {
            rig.start()
            return this
        }

        fun foreground(): InAppRig {
            iam.onForeground()
            rig.settle()
            return this
        }

        fun events(): List<Map<*, *>> = server.of("/in-app-messages/[^/]+/events$").map { it.body as Map<*, *> }
        fun fetches() = server.requests.filter { it.method == "GET" && it.path.contains("/in-app-messages") }
    }

    // ---- decoding ----

    @Test
    fun decodesTheContractExample() {
        val example = Contract.find("GET", "/api/v1/sdk/devices/", 200) { it.path.contains("/in-app-messages") }
        val list = InAppDecoder.decodeList(fill(example.response, mapOf("in_app_message_id" to "01IAM")))!!
        val m = list.single()
        assertEquals("01IAM", m.id)
        assertEquals(10, m.priority)
        assertEquals(listOf(InAppCondition.SessionStart, InAppCondition.Trigger("level", InAppTriggerOp.GT, 4L)), m.triggers)
        assertEquals(InAppFrequency(InAppFrequency.Kind.INTERVAL, 24, 3), m.frequency)
        assertEquals(InAppLayout.MODAL, m.content.layout)
        assertEquals("https://cdn.example.com/pro.png", m.content.imageUrl)
        assertEquals(0xFF4F46E5.toInt(), m.content.colors.buttonBackground)
        assertEquals(0x80000000.toInt(), m.content.colors.overlay)
        assertNull(m.content.darkColors)
        assertEquals(PusheeInAppAction.DeepLink("myapp://upgrade"), m.content.buttons[0].action)
        assertEquals(InAppButton.Style.SECONDARY, m.content.buttons[1].style)
        assertEquals(0, m.serverShownCount)
    }

    @Test
    fun skipsMessagesWithUnknownKindsAndKeepsTheRest() {
        val list = InAppDecoder.decodeList(
            mapOf(
                "messages" to listOf(
                    message(id = "layout", layout = "carousel"),
                    message(id = "trigger", triggers = listOf(mapOf("type" to "geofence"))),
                    message(id = "frequency", frequency = mapOf("type" to "hourly")),
                    message(id = "action", buttons = listOf(button("b", mapOf("type" to "share")))),
                    message(id = "js", buttons = listOf(button("b", mapOf("type" to "deep_link", "url" to "javascript:alert(1)")))),
                    message(id = "date", startsAt = "next tuesday"),
                    "not an object",
                    message(id = "ok"),
                ),
            ),
        )!!
        assertEquals(listOf("ok"), list.map { it.id })
        assertNull(InAppDecoder.decodeList(listOf<Any>()))
    }

    @Test
    fun parsesDatesWithOffsetsAndFractions() {
        assertEquals(0L, InAppDecoder.parseDate("1970-01-01T00:00:00Z"))
        assertEquals(1_796_637_600_000L, InAppDecoder.parseDate("2026-12-07T10:00:00Z"))
        assertEquals(1_796_637_600_123L, InAppDecoder.parseDate("2026-12-07T11:00:00.123456+01:00"))
        assertNull(InAppDecoder.parseDate("2026-12-07"))
        assertEquals(0xFF112233.toInt(), InAppColors.parse("#112233"))
        assertEquals(0x44112233, InAppColors.parse("#11223344"))
        assertNull(InAppColors.parse("red"))
    }

    // ---- evaluator ----

    private fun ctx(
        now: Long = 1_000_000L,
        moment: InAppMoment = InAppMoment.None,
        triggers: Map<String, Any> = emptyMap(),
        states: Map<String, InAppMessageState> = emptyMap(),
        session: Int = 1,
        sessionStartedAt: Long? = now,
    ) = InAppEvaluationContext(now, moment, sessionStartedAt, session, triggers, states)

    @Test
    fun comparesTriggersLikeTheModel() {
        val c = InAppEvaluator::compare
        assertTrue(c(7L, InAppTriggerOp.EQ, "7"))
        assertTrue(c(7.0, InAppTriggerOp.EQ, "7"))
        assertTrue(c(7.5, InAppTriggerOp.EQ, "7.5"))
        assertTrue(c(true, InAppTriggerOp.EQ, "true"))
        assertFalse(c(null, InAppTriggerOp.EQ, "7"))
        assertTrue(c(null, InAppTriggerOp.NEQ, "7"))
        assertTrue(c("8", InAppTriggerOp.GT, 7L))
        assertFalse(c("8a", InAppTriggerOp.GT, 7L))
        assertFalse(c(true, InAppTriggerOp.GT, 0L))
        assertTrue(c(-1.5, InAppTriggerOp.LT, "0"))
        assertTrue(c("x", InAppTriggerOp.EXISTS, null))
        assertFalse(c(null, InAppTriggerOp.EXISTS, null))
    }

    @Test
    fun momentsHoldOnlyDuringTheirEvaluation() {
        val start = decode(message())
        val event = decode(message(triggers = listOf(mapOf("type" to "event", "name" to "checkout_done"))))
        assertTrue(InAppEvaluator.isEligible(start, ctx(moment = InAppMoment.SessionStart)))
        assertFalse(InAppEvaluator.isEligible(start, ctx()))
        assertTrue(InAppEvaluator.isEligible(event, ctx(moment = InAppMoment.Event("checkout_done"))))
        assertFalse(InAppEvaluator.isEligible(event, ctx(moment = InAppMoment.Event("Checkout_done"))))
    }

    @Test
    fun sessionTimeAndScheduleWindow() {
        val timed = decode(message(triggers = listOf(mapOf("type" to "session_time", "seconds" to 30))))
        assertFalse(InAppEvaluator.isEligible(timed, ctx(now = 29_999, sessionStartedAt = 0)))
        assertTrue(InAppEvaluator.isEligible(timed, ctx(now = 30_000, sessionStartedAt = 0)))
        assertFalse(InAppEvaluator.isEligible(timed, ctx(sessionStartedAt = null)))

        val windowed = decode(message(triggers = emptyList(), startsAt = "1970-01-01T00:00:10Z", endsAt = "1970-01-01T00:00:20Z"))
        assertFalse(InAppEvaluator.isEligible(windowed, ctx(now = 9_999)))
        assertTrue(InAppEvaluator.isEligible(windowed, ctx(now = 10_000)))
        assertFalse(InAppEvaluator.isEligible(windowed, ctx(now = 20_000)))
    }

    @Test
    fun frequencyCombinesLocalAndServerState() {
        val once = decode(message(frequency = mapOf("type" to "once"), state = mapOf("shown_count" to 1, "last_shown_at" to null)))
        assertFalse(InAppEvaluator.frequencyAllows(once, null, 1, 0))

        val every = decode(message(frequency = mapOf("type" to "every_session", "max_times" to 2)))
        assertTrue(InAppEvaluator.frequencyAllows(every, InAppMessageState(1, 0, 1), 2, 0))
        assertFalse(InAppEvaluator.frequencyAllows(every, InAppMessageState(1, 0, 2), 2, 0))
        assertFalse(InAppEvaluator.frequencyAllows(every, InAppMessageState(2, 0, 1), 3, 0))

        val hour = 3_600_000L
        val interval = decode(
            message(frequency = mapOf("type" to "interval", "hours" to 24, "max_times" to 3), state = mapOf("shown_count" to 1, "last_shown_at" to "1970-01-02T00:00:00Z")),
        )
        // The server's later time wins over the local one.
        assertFalse(InAppEvaluator.frequencyAllows(interval, InAppMessageState(1, 0, 1), 2, 47 * hour))
        assertTrue(InAppEvaluator.frequencyAllows(interval, InAppMessageState(1, 0, 1), 2, 48 * hour))
        // The local, larger count wins over the server's.
        assertFalse(InAppEvaluator.frequencyAllows(interval, InAppMessageState(3, 0, 1), 2, 100 * hour))
    }

    @Test
    fun selectsTheHighestPriorityThenTheSmallestId() {
        val list = listOf(decode(message(id = "b", priority = 5)), decode(message(id = "a", priority = 5)), decode(message(id = "c", priority = 1)))
        assertEquals("a", InAppEvaluator.select(list, ctx(moment = InAppMoment.SessionStart))?.id)
        assertNull(InAppEvaluator.select(list, ctx()))
    }

    // ---- controller ----

    @Test
    fun aSessionStartFetchesEvaluatesShowsAndReportsTheImpression() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message())
        r.start().foreground()

        assertEquals(1, r.fetches().size)
        assertEquals(listOf("m1"), r.platform.shown.map { it.id })
        assertEquals(listOf(mapOf("type" to "impression")), r.events())
        val state = InAppStorage(r.rig.store).states()["m1"]!!
        assertEquals(1, state.shownCount)
        assertEquals(1, state.lastSession)
    }

    @Test
    fun theFirstLaunchFetchesOnceTheDeviceIsRegistered() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message())
        r.rig.platform.token = null
        r.start().foreground()
        assertEquals(0, r.fetches().size)

        r.rig.engine.onPushToken(ANDROID_TOKEN)
        r.rig.settle()
        assertEquals(1, r.fetches().size)
        assertEquals(1, r.platform.shown.size)
    }

    @Test
    fun sendsTheCachedEtagAndKeepsTheCacheOn304() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message(triggers = listOf(mapOf("type" to "event", "name" to "go"))))
        r.start().foreground()
        assertNull(r.fetches()[0].headers["If-None-Match"])

        r.iam.onBackground()
        r.scheduler.advance(PusheeInAppMessages.SESSION_TIMEOUT_MS)
        r.foreground()
        assertEquals(2, r.fetches().size)
        assertEquals("\"v1\"", r.fetches()[1].headers["If-None-Match"])

        r.iam.triggerEvent("go")
        r.rig.settle()
        assertEquals(1, r.platform.shown.size)
    }

    @Test
    fun fetchesAtMostOnceAMinuteAndStartsSessionsAfter30Minutes() {
        val r = InAppRig()
        r.start().foreground()
        r.iam.onBackground()
        r.scheduler.advance(29 * 60_000L)
        r.foreground() // the same session
        assertEquals(1, r.fetches().size)

        r.iam.onBackground()
        r.scheduler.advance(30 * 60_000L)
        r.foreground()
        assertEquals(2, r.fetches().size)
    }

    @Test
    fun usesTheCachedListOfflineAndAcrossRestarts() {
        val store = InMemoryStore()
        val server = FakeServer()
        val scheduler = ManualScheduler()
        server.inAppMessages = listOf(message(frequency = mapOf("type" to "interval", "hours" to 1)))
        InAppRig(store = store, server = server, scheduler = scheduler).start().foreground()

        server.offline = true
        scheduler.advance(2 * 3_600_000L)
        val second = InAppRig(store = store, server = server, scheduler = scheduler).start().foreground()
        assertEquals(1, second.fetches().size - 1) // the first rig's fetch plus this failed one
        assertEquals(listOf("m1"), second.platform.shown.map { it.id })
    }

    @Test
    fun aListOfAnotherSubscriberIsNotUsed() {
        val store = InMemoryStore()
        InAppStorage(store).saveCache(InAppCache("someone-else", "\"old\"", Json.encode(mapOf("messages" to listOf(message())))))
        val r = InAppRig(store = store)
        r.server.offline = false
        r.server.once("/in-app-messages", 503)
        r.start().foreground()
        assertNull(r.fetches().single().headers["If-None-Match"])
        assertTrue(r.platform.shown.isEmpty())
        assertNull(InAppStorage(store).cache())
    }

    @Test
    fun a401OnTheFetchRegistersAgainAndRetriesOnce() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message())
        r.start()
        r.server.once("/in-app-messages", 401, mapOf("message" to "Unauthenticated."))
        r.foreground()
        assertEquals(2, r.server.of("^/api/v1/sdk/devices$").size)
        assertEquals(2, r.fetches().size)
        assertEquals(1, r.platform.shown.size)
    }

    @Test
    fun aSecond401UsesTheCache() {
        val r = InAppRig()
        r.start()
        r.server.once("/in-app-messages", 401)
        r.server.once("/in-app-messages", 401)
        r.foreground()
        assertEquals(2, r.fetches().size)
        assertTrue(r.platform.shown.isEmpty())
    }

    @Test
    fun triggersEvaluateAndAreValidated() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message(triggers = listOf(mapOf("type" to "trigger", "key" to "level", "op" to "gt", "value" to 4))))
        r.start().foreground()
        assertTrue(r.platform.shown.isEmpty())

        r.iam.addTrigger("bad key", 9)
        r.iam.addTrigger("level", "x".repeat(257))
        r.rig.settle()
        assertEquals(emptyMap<String, Any>(), r.iam.triggers)

        r.iam.addTriggers(mapOf("level" to 5, "vip" to true))
        r.rig.settle()
        assertEquals(mapOf<String, Any>("level" to 5L, "vip" to true), r.iam.triggers)
        assertEquals(1, r.platform.shown.size)

        r.iam.removeTrigger("vip")
        r.iam.clearTriggers()
        assertTrue(r.iam.triggers.isEmpty())
    }

    @Test
    fun pausedSkipsEvaluationsAndResumeEvaluatesStates() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message(triggers = listOf(mapOf("type" to "trigger", "key" to "k", "op" to "exists"))))
        r.start().foreground()
        r.iam.pause()
        r.iam.addTrigger("k", "v")
        r.rig.settle()
        assertTrue(r.platform.shown.isEmpty())
        r.iam.resume()
        r.rig.settle()
        assertEquals(1, r.platform.shown.size)
    }

    @Test
    fun sessionTimeTimersFireWhileInTheForeground() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message(triggers = listOf(mapOf("type" to "session_time", "seconds" to 30))))
        r.start().foreground()
        r.scheduler.advance(10_000)
        r.iam.onBackground()
        r.scheduler.advance(30_000)
        assertTrue(r.platform.shown.isEmpty())
        r.foreground() // within 30 minutes: the same session, its time already passed 30 s
        assertTrue(r.platform.shown.isEmpty()) // timers only fire for thresholds still ahead
        r.iam.onBackground()
        r.scheduler.advance(PusheeInAppMessages.SESSION_TIMEOUT_MS)
        r.foreground()
        r.scheduler.advance(29_999)
        assertTrue(r.platform.shown.isEmpty())
        r.scheduler.advance(1)
        assertEquals(1, r.platform.shown.size)
    }

    @Test
    fun oneMessageAtATimeAndEverySessionFrequency() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message(id = "a", triggers = listOf(mapOf("type" to "event", "name" to "go"))), message(id = "b", priority = 1, triggers = listOf(mapOf("type" to "event", "name" to "go"))))
        r.start().foreground()
        r.iam.triggerEvent("go")
        r.iam.triggerEvent("go")
        r.rig.settle()
        assertEquals(listOf("b"), r.platform.shown.map { it.id })

        r.platform.interaction!!.dismissed()
        r.rig.settle()
        r.iam.triggerEvent("go")
        r.rig.settle()
        assertEquals(listOf("b", "a"), r.platform.shown.map { it.id }) // b was shown this session
        assertEquals(listOf("impression", "dismiss", "impression"), r.events().map { it["type"] })
    }

    @Test
    fun aMessageThatCannotBeShownIsNotCounted() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message())
        r.platform.canShow = false
        r.start().foreground()
        assertTrue(r.events().isEmpty())
        assertTrue(InAppStorage(r.rig.store).states().isEmpty())
    }

    @Test
    fun buttonsReportClickCallTheListenerAndPerformTheAction() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(
            message(
                triggers = listOf(mapOf("type" to "event", "name" to "go")),
                buttons = listOf(
                    button("open", mapOf("type" to "open_url", "url" to "https://example.com")),
                    button("tag", mapOf("type" to "set_tag", "key" to "plan", "value" to "pro")),
                    button("perm", mapOf("type" to "request_push_permission")),
                ),
            ),
            message(id = "m0", triggers = listOf(mapOf("type" to "event", "name" to "track")), buttons = listOf(button("track", mapOf("type" to "track_event", "name" to "second")))),
            message(id = "m2", triggers = listOf(mapOf("type" to "event", "name" to "second"))),
        )
        r.start().foreground()
        val clicks = ArrayList<PusheeInAppClick>()
        val sub = r.iam.onClick { clicks.add(it) }

        fun tap(index: Int, event: String = "go") {
            r.iam.triggerEvent(event)
            r.rig.settle()
            val shown = r.platform.shown.last()
            r.platform.interaction!!.buttonTapped(shown.content.buttons[index])
            r.rig.settle()
        }

        // every_session: start a new session for each tap.
        fun newSession() {
            r.iam.onBackground()
            r.scheduler.advance(PusheeInAppMessages.SESSION_TIMEOUT_MS)
            r.foreground()
        }

        tap(0)
        assertEquals(listOf("https://example.com"), r.platform.opened)
        assertEquals(PusheeInAppClick("m1", "open", PusheeInAppAction.OpenUrl("https://example.com")), clicks.single())
        assertEquals(mapOf("type" to "click", "button_id" to "open"), r.events().last())
        assertEquals(1, r.platform.dismissed)

        newSession()
        tap(1)
        assertEquals(mapOf("plan" to "pro"), (r.server.of("/tags$").single().body as Map<*, *>)["tags"])

        newSession()
        tap(2)
        assertEquals(1, r.platform.permissionRequests)

        newSession()
        tap(0, "track")
        assertEquals("m2", r.platform.shown.last().id)

        sub.remove()
        assertEquals(4, clicks.size)
        // No dismiss for a button tap.
        assertEquals(0, r.events().count { it["type"] == "dismiss" })
    }

    @Test
    fun withoutConsentNothingIsFetchedShownOrStored() {
        val r = InAppRig(consentRequired = true)
        r.server.inAppMessages = listOf(message(triggers = listOf(mapOf("type" to "trigger", "key" to "k", "op" to "exists"))))
        r.start().foreground()
        r.iam.addTrigger("k", 1)
        r.rig.settle()
        assertTrue(r.server.requests.isEmpty())
        assertTrue(r.platform.shown.isEmpty())
        assertNull((r.rig.store as InMemoryStore).items[InAppStorage.SESSION])

        r.rig.engine.setConsentGiven(true)
        r.rig.settle()
        assertEquals(1, r.fetches().size)
        assertEquals(1, r.platform.shown.size)
        assertEquals(1, r.events().size)
    }

    @Test
    fun eventsAreRetriedAndA401RegistersAgainOnce() {
        val r = InAppRig()
        r.server.inAppMessages = listOf(message())
        r.start()
        r.server.once("/in-app-messages/[^/]+/events$", 503)
        r.foreground()
        assertEquals(1, r.events().size)
        r.scheduler.advance(500)
        assertEquals(2, r.events().size)

        r.server.once("/in-app-messages/[^/]+/events$", 401)
        r.server.once("/in-app-messages/[^/]+/events$", 401)
        r.platform.interaction!!.dismissed()
        r.rig.settle()
        assertEquals(4, r.events().size)
        assertEquals(2, r.server.of("^/api/v1/sdk/devices$").size)
        r.scheduler.advance(10 * 60_000L)
        assertEquals(4, r.events().size) // dropped after the second 401
    }

    // ---- wire format ----

    @Test
    fun theFetchUsesTheContractsPathAndHeaders() {
        val example = Contract.find("GET", "/api/v1/sdk/devices/", 200) { it.path.contains("/in-app-messages") }
        val r = InAppRig()
        r.start().foreground()
        val req = r.fetches().single()
        assertEquals(fill(example.path, mapOf("subscriber_id" to SUBSCRIBER)), req.path)
        assertNull(req.body)
        assertEquals(mapOf("Accept" to "application/json", "X-Pushee-App-Key" to APP_KEY, "X-Pushee-Device-Secret" to r.rig.secret()), req.headers)
    }

    @Test
    fun eventBodiesEqualTheContract() {
        val example = Contract.find("POST", "/api/v1/sdk/devices/", 204) { it.path.contains("/in-app-messages/") }
        val r = InAppRig()
        r.start()
        r.rig.engine.sendInAppEvent("01IAM", PusheeInAppEventType.CLICK, "upgrade")
        r.rig.engine.sendInAppEvent("01IAM", PusheeInAppEventType.IMPRESSION, "ignored")
        r.rig.settle()
        val (click, impression) = r.server.of("/in-app-messages/")
        assertEquals("POST", click.method)
        assertEquals(fill(example.path, mapOf("subscriber_id" to SUBSCRIBER, "in_app_message_id" to "01IAM")), click.path)
        assertEquals(example.request, click.body)
        assertEquals(mapOf("type" to "impression"), impression.body)
        assertEquals(r.rig.secret(), click.headers["X-Pushee-Device-Secret"])
    }

    @Test
    fun queuedEventsSurviveARestart() {
        val r = InAppRig()
        r.server.offline = true
        r.start()
        r.rig.engine.sendInAppEvent("01IAM", PusheeInAppEventType.DISMISS, null)
        r.rig.settle()
        r.server.offline = false
        val next = r.rig.relaunch().start()
        assertNotNull(next.server.of("/in-app-messages/01IAM/events$").lastOrNull { it.body == mapOf("type" to "dismiss") })
    }
}
