package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The contract's client rules: retries, 401 recovery, 402, offline queue, consent, identity refresh. */
class BehaviourTest {
    private val registrations = "^/api/v1/sdk/devices$"

    // ---- retries ----

    @Test
    fun retries5xxAndNetworkErrorsWithBackoff() {
        val rig = Rig()
        rig.server.once(registrations, 503)
        rig.server.onceNetworkError(registrations)
        rig.start()
        assertEquals(1, rig.server.of(registrations).size)
        assertNull(rig.engine.subscriberId)

        rig.scheduler.advance(500) // attempt 0: 0.5-1 s (random 0 -> 0.5 s)
        assertEquals(2, rig.server.of(registrations).size)
        rig.scheduler.advance(999) // attempt 1: 1-2 s
        assertEquals(2, rig.server.of(registrations).size)
        rig.scheduler.advance(1)
        assertEquals(3, rig.server.of(registrations).size)
        assertEquals(SUBSCRIBER, rig.engine.subscriberId)
    }

    @Test
    fun waitsForRetryAfterOn429() {
        val rig = Rig()
        rig.server.once(registrations, 429, mapOf("message" to "Too Many Attempts."), mapOf("retry-after" to "30"))
        rig.start()
        rig.engine.onForeground() // a foreground does not cut a Retry-After short
        rig.scheduler.advance(30_000)
        assertEquals(1, rig.server.of(registrations).size)
        rig.scheduler.advance(500)
        assertEquals(2, rig.server.of(registrations).size)
    }

    @Test
    fun aForegroundRetriesAWaitingCallAtOnce() {
        val rig = Rig()
        rig.server.once(registrations, 500)
        rig.start()
        rig.engine.onForeground()
        rig.settle()
        assertEquals(2, rig.server.of(registrations).size)
    }

    @Test
    fun customEventsAreBatchedAtMost50PerRequest() {
        val rig = Rig().start()
        repeat(60) { rig.engine.trackEvent("level_up", mapOf("level" to it)) }
        rig.settle()
        val batches = rig.server.of("/devices/[^/]+/events$").map { ((it.body as Map<*, *>)["events"] as List<*>).size }
        assertEquals(listOf(50, 10), batches)
    }

    @Test
    fun aCustomEvent422DropsTheBatchWithoutRetry() {
        val rig = Rig().start()
        rig.server.once("/devices/[^/]+/events$", 422, mapOf("message" to "x", "errors" to mapOf("events.0.name" to listOf("x"))))
        val result = rig.resultOf(rig.engine.trackEvent("purchase"))
        assertEquals(listOf("events.0.name"), (result as PusheeResult.Failure).error.fields)
        rig.scheduler.advance(10 * 60_000)
        assertEquals(1, rig.server.of("/devices/[^/]+/events$").size)
    }

    // ---- rejected tags ----

    @Test
    fun rejectedTagsAreLoggedAsAWarningAndTheCallSucceeds() {
        val rig = Rig().start()
        rig.server.once("/tags$", 200, mapOf("tags" to mapOf("plan" to "pro"), "rejected_tags" to listOf("level", "birthday")))
        val result = rig.resultOf(rig.engine.setTags(mapOf("plan" to "pro", "level" to "high", "birthday" to "soon")))
        assertEquals(mapOf("plan" to "pro"), (result as PusheeResult.Success).value)
        val warnings = rig.logs.filter { it.first == PusheeLogLevel.WARN && it.second.contains("Tags left out") }
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].second.contains("birthday, level"))
        assertFalse(warnings[0].second.contains("high"))
    }

    // ---- 401 ----

    @Test
    fun a401OnADeviceCallRegistersAgainAndRetriesOnce() {
        val rig = Rig().start()
        rig.server.once("/tags$", 401, mapOf("message" to "Unauthenticated."))
        val result = rig.resultOf(rig.engine.setTags(mapOf("plan" to "pro")))
        assertTrue(result is PusheeResult.Success)
        assertEquals(2, rig.server.of(registrations).size)
        assertEquals(2, rig.server.of("/tags$").size)
    }

    @Test
    fun aSecond401IsFinal() {
        val rig = Rig().start()
        rig.server.once("/tags$", 401)
        rig.server.once("/tags$", 401)
        val result = rig.resultOf(rig.engine.setTags(mapOf("plan" to "pro")))
        assertEquals(PusheeErrorCode.UNAUTHENTICATED, (result as PusheeResult.Failure).error.code)
        assertEquals(2, rig.server.of("/tags$").size)
    }

    @Test
    fun a401OnRegistrationRequestsANewFcmTokenOnce() {
        val rig = Rig()
        rig.platform.nextTokenAfterDelete = "fcm-token-new:APA91b-after-delete"
        rig.server.once(registrations, 401)
        rig.start()
        assertEquals(1, rig.platform.deletedTokens)
        val regs = rig.server.of(registrations)
        assertEquals(2, regs.size)
        assertEquals("fcm-token-new:APA91b-after-delete", (regs[1].body as Map<*, *>)["token"])
        assertEquals(rig.secret(), (regs[1].body as Map<*, *>)["device_secret"]) // never a new secret
        assertEquals(SUBSCRIBER, rig.engine.subscriberId)
    }

    @Test
    fun a401OnRegistrationWithoutANewTokenFailsQueuedCalls() {
        val rig = Rig()
        rig.platform.nextTokenAfterDelete = ANDROID_TOKEN
        rig.server.once(registrations, 401)
        val task = rig.engine.setTags(mapOf("plan" to "pro"))
        rig.start()
        assertEquals(PusheeErrorCode.UNAUTHENTICATED, (rig.resultOf(task) as PusheeResult.Failure).error.code)
        assertEquals(1, rig.server.of(registrations).size)
    }

    // ---- 402 and other 4xx ----

    @Test
    fun a402PausesRegistrationForAnHourAcrossLaunches() {
        val rig = Rig()
        rig.server.once(registrations, 402, Contract.examples["subscriber-limit-reached"])
        val task = rig.engine.setTags(mapOf("plan" to "pro"))
        rig.start()
        assertEquals(PusheeErrorCode.SUBSCRIBER_LIMIT_REACHED, (rig.resultOf(task) as PusheeResult.Failure).error.code)
        assertEquals(1, rig.logs.count { it.first == PusheeLogLevel.ERROR && it.second.contains("subscriber_limit_reached") })

        rig.scheduler.advance(30 * 60_000)
        rig.relaunch().start()
        assertEquals(1, rig.server.of(registrations).size)

        rig.scheduler.advance(31 * 60_000)
        val later = rig.relaunch().start()
        assertEquals(2, rig.server.of(registrations).size)
        assertEquals(SUBSCRIBER, later.engine.subscriberId)
    }

    @Test
    fun a404RegistrationIsNotRetried() {
        val rig = Rig()
        rig.server.once(registrations, 404, mapOf("message" to "Not found."))
        rig.start()
        rig.scheduler.advance(60 * 60_000)
        assertEquals(1, rig.server.of(registrations).size)
        assertTrue(rig.logs.any { it.second.contains("No Android app with this application id") })
    }

    // ---- offline queue ----

    @Test
    fun callsMadeOfflineSurviveARestart() {
        val rig = Rig().start()
        rig.server.offline = true
        rig.engine.setTags(mapOf("plan" to "pro"))
        rig.engine.login("user-42")
        rig.engine.trackEvent("purchase", mapOf("sku" to "A-1"), 9.99)
        rig.settle()
        assertNotNull((rig.store as InMemoryStore).items[StoreKeys.OUTBOX])

        // The app is killed; the next launch has the network back.
        rig.server.offline = false
        rig.relaunch().start()
        assertEquals(mapOf("tags" to mapOf("plan" to "pro")), rig.server.of("/tags$").last().body)
        assertEquals(mapOf("external_id" to "user-42"), rig.server.of("/identity$").last().body)
        val events = rig.server.of("/devices/[^/]+/events$").last().body as Map<*, *>
        assertEquals("purchase", ((events["events"] as List<*>).single() as Map<*, *>)["name"])
        assertNull((rig.store as InMemoryStore).items[StoreKeys.OUTBOX])
    }

    @Test
    fun callsWaitForTheFirstRegistration() {
        val rig = Rig()
        rig.platform.token = null
        rig.start()
        val task = rig.engine.setTags(mapOf("plan" to "pro"))
        rig.settle()
        assertTrue(rig.server.requests.isEmpty())
        assertFalse(task.isComplete)

        rig.engine.onPushToken(ANDROID_TOKEN)
        assertTrue(rig.resultOf(task) is PusheeResult.Success)
        assertEquals(listOf("/api/v1/sdk/devices", "/api/v1/sdk/devices/$SUBSCRIBER/tags"), rig.server.requests.map { it.path })
    }

    @Test
    fun deliveryEventsOlderThanAnHourAreDropped() {
        val rig = Rig().start()
        rig.server.offline = true
        rig.engine.handleReceived(Payload.parse(mapOf("pushee_id" to "n-1")))
        rig.settle()
        rig.scheduler.time += 61 * 60_000
        rig.server.offline = false
        rig.engine.onNetworkAvailable()
        rig.scheduler.advance(10 * 60_000)
        assertEquals(1, rig.server.of("^/api/v1/sdk/events$").size) // only the first, failed attempt
    }

    // ---- permission, opt-out, consent ----

    @Test
    fun registersWithNotificationsDisabledAndAgainOncePermitted() {
        val rig = Rig()
        rig.platform.permitted = false
        rig.start()
        assertEquals(false, (rig.server.requests.first().body as Map<*, *>)["notifications_enabled"])
        rig.platform.permitted = true
        rig.engine.onForeground()
        rig.settle()
        val regs = rig.server.of(registrations)
        assertEquals(2, regs.size)
        assertEquals(true, (regs[1].body as Map<*, *>)["notifications_enabled"])
    }

    @Test
    fun theInAppOptOutSendsNotificationsDisabledAndIsRemembered() {
        val rig = Rig().start()
        rig.engine.setPushEnabled(false)
        rig.settle()
        assertEquals(false, (rig.server.of(registrations).last().body as Map<*, *>)["notifications_enabled"])
        val next = rig.relaunch().start()
        assertFalse(next.engine.pushEnabled)
        assertEquals(false, (rig.server.of(registrations).last().body as Map<*, *>)["notifications_enabled"])
    }

    @Test
    fun withConsentRequiredNothingIsSentOrStoredBeforeConsent() {
        val rig = Rig(consentRequired = true).start()
        val login = rig.engine.login("user-42")
        val event = rig.engine.trackEvent("purchase")
        rig.engine.handleReceived(Payload.parse(mapOf("pushee_id" to "n-1")))
        rig.settle()
        assertTrue(rig.server.requests.isEmpty())
        assertTrue((rig.store as InMemoryStore).items.isEmpty())
        assertEquals(PusheeErrorCode.CONSENT_REQUIRED, (rig.resultOf(event) as PusheeResult.Failure).error.code)

        rig.engine.setConsentGiven(true)
        assertTrue(rig.resultOf(login) is PusheeResult.Success)
        assertEquals(1, rig.server.of(registrations).size)
        assertEquals(mapOf("external_id" to "user-42"), rig.server.of("/identity$").single().body)
        assertEquals("user-42", (rig.store as InMemoryStore).items[StoreKeys.EXTERNAL_ID])

        // Consent is remembered; revoking it stops requests.
        val next = Rig(rig.store, rig.server, rig.platform, rig.scheduler, consentRequired = true).start()
        assertEquals(2, rig.server.of(registrations).size)
        next.engine.setConsentGiven(false)
        next.engine.setTags(mapOf("plan" to "pro"))
        next.settle()
        assertTrue(rig.server.of("/tags$").isEmpty())
    }

    // ---- identity verification ----

    @Test
    fun identifiesAgainWithAFreshHashWhenRegistrationSaysUnverified() {
        val hash = "86a7fc2883ace458e6fe1fb45d4672e7a35adc38383b0e1b0870cd6a42d1ddd8"
        val first = Rig().start()
        first.resultOf(first.engine.login("user-42"))
        first.server.identity = mapOf("required" to true, "verified" to false)
        var asked = 0
        val rig = Rig(first.store, first.server, first.platform, first.scheduler, identityHashProvider = { id ->
            asked++
            assertEquals("user-42", id)
            hash
        }).start()
        assertEquals(1, asked)
        assertEquals(mapOf("external_id" to "user-42", "identity_hash" to hash), rig.server.of("/identity$").last().body)
    }

    @Test
    fun aRejectedHashIsReplacedOnceFromTheProvider() {
        val stale = "a".repeat(64)
        val fresh = "86a7fc2883ace458e6fe1fb45d4672e7a35adc38383b0e1b0870cd6a42d1ddd8"
        val rig = Rig(identityHashProvider = { fresh }).start()
        rig.server.once("/identity$", 422, mapOf("message" to "Identity hash is invalid.", "errors" to mapOf("identity_hash" to listOf("x"))))
        val result = rig.resultOf(rig.engine.login("user-42", stale))
        assertEquals(PusheeResult.Success(IdentityResult(SUBSCRIBER, "user-42", true)), result)
        val sent = rig.server.of("/identity$").map { (it.body as Map<*, *>)["identity_hash"] }
        assertEquals(listOf(stale, fresh), sent)
    }

    // ---- attribution, listeners, storage ----

    @Test
    fun customEventsCarryTheLastOpenedNotificationFor24Hours() {
        val rig = Rig().start()
        rig.engine.handleOpened(PusheeNotificationOpened(Payload.parse(mapOf("pushee_id" to "n-42")), null))
        rig.resultOf(rig.engine.trackEvent("purchase"))
        rig.scheduler.time += 25 * 60 * 60_000L
        rig.resultOf(rig.engine.trackEvent("purchase"))
        val notifications = rig.server.of("/devices/[^/]+/events$").map { (((it.body as Map<*, *>)["events"] as List<*>).single() as Map<*, *>)["notification"] }
        assertEquals(listOf("n-42", null), notifications)
    }

    @Test
    fun opensBeforeAListenerIsAddedAreDeliveredToIt() {
        val rig = Rig().start()
        val opened = PusheeNotificationOpened(Payload.parse(mapOf("pushee_id" to "n-1", "deep_link" to "acme://x")), "track")
        rig.engine.handleOpened(opened)
        val seen = ArrayList<PusheeNotificationOpened>()
        rig.engine.addNotificationOpenedListener { seen.add(it) }
        assertEquals(listOf(opened), seen)
        rig.engine.handleOpened(opened)
        assertEquals(2, seen.size)
    }

    @Test
    fun aStorageReadErrorNeverRegistersWithANewSecret() {
        val rig = Rig(store = BrokenStore(failReads = true))
        val task = rig.engine.setTags(mapOf("plan" to "pro"))
        rig.start()
        assertTrue(rig.server.requests.isEmpty())
        assertEquals(PusheeErrorCode.STORAGE_FAILED, (rig.resultOf(task) as PusheeResult.Failure).error.code)
    }

    @Test
    fun aSecretThatCannotBeStoredIsNeverSent() {
        val rig = Rig(store = BrokenStore(failReads = false)).start()
        assertTrue(rig.server.requests.isEmpty())
    }

    @Test
    fun neverLogsTheSecretTokenOrAppKey() {
        val rig = Rig()
        rig.server.once(registrations, 500)
        rig.server.once(registrations, 401)
        rig.platform.nextTokenAfterDelete = ANDROID_TOKEN
        rig.start()
        rig.scheduler.advance(10_000)
        rig.engine.login("user-42", "a".repeat(64))
        rig.scheduler.advance(10_000)
        val secret = rig.secret()
        for ((_, message) in rig.logs) {
            assertFalse(message.contains(secret))
            assertFalse(message.contains(ANDROID_TOKEN))
            assertFalse(message.contains(APP_KEY))
            assertFalse(message.contains("a".repeat(64)))
        }
        assertTrue(rig.logs.isNotEmpty())
    }
}
