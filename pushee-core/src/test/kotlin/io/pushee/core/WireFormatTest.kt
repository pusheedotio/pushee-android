package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The SDK's requests compared with the example blocks of docs/sdk-contract.md (via the synced
 * fixture): same method, path, headers, and the same JSON keys and values.
 */
class WireFormatTest {
    private fun androidRig(): Rig {
        val example = Contract.find("POST", "/api/v1/sdk/devices", 201) { (it.request as Map<*, *>)["platform"] == "android" }
        val request = example.request as Map<*, *>
        val rig = Rig()
        rig.platform.device = DeviceInfo("com.acme.app", request["timezone"] as String, request["language"] as String, request["country"] as String)
        rig.platform.token = request["token"] as String
        return rig
    }

    // ---- POST /api/v1/sdk/devices ----

    @Test
    fun firstAndroidRegistrationSendsTheContractBody() {
        val example = Contract.find("POST", "/api/v1/sdk/devices", 201) { (it.request as Map<*, *>)["platform"] == "android" }
        val rig = androidRig()
        rig.server.subscriberId = "android-sub"
        rig.start()

        val req = rig.server.of("^/api/v1/sdk/devices$").single()
        assertEquals("POST", req.method)
        assertEquals("$BASE_URL/api/v1/sdk/devices", req.url)
        assertSubset(fill(example.request, mapOf("android_device_secret" to rig.secret())) as Map<*, *>, req.body as Map<*, *>)
        assertEquals(ANDROID_TOKEN, (req.body as Map<*, *>)["token"])
        assertFalse((req.body as Map<*, *>).containsKey("apns_environment"))
        assertEquals("android-sub", rig.engine.subscriberId)
    }

    @Test
    fun sdkVersionHasTheContractShapeAndIsSent() {
        // The contract's example shows some version; this SDK sends its own (like the Expo SDK's test).
        val example = Contract.find("POST", "/api/v1/sdk/devices", 201)
        val shape = Regex("^[0-9A-Za-z.+_-]{1,32}$")
        assertTrue(shape.matches((example.request as Map<*, *>)["sdk_version"] as String))
        assertTrue(shape.matches(PusheeSdk.VERSION))
        val rig = Rig().start()
        assertEquals(PusheeSdk.VERSION, (rig.server.requests.first().body as Map<*, *>)["sdk_version"])
    }

    @Test
    fun registrationSendsTheAppKeyAndJsonHeadersAndNoSecretHeader() {
        val rig = Rig().start()
        val req = rig.server.of("^/api/v1/sdk/devices$").single()
        assertEquals(
            mapOf("Accept" to "application/json", "Content-Type" to "application/json", "X-Pushee-App-Key" to APP_KEY),
            req.headers,
        )
    }

    @Test
    fun registrationSendsOnlyDocumentedFieldsAndOmitsUnknownValues() {
        val rig = Rig()
        rig.platform.device = DeviceInfo("com.acme.app", null, null, null)
        rig.start()
        val body = rig.server.requests.first().body as Map<*, *>
        assertTrue(Registration.FIELDS.containsAll(body.keys.map { it.toString() }))
        assertFalse(body.containsKey("timezone"))
        assertFalse(body.containsKey("language"))
        assertFalse(body.containsKey("country"))
        assertEquals(true, body["notifications_enabled"])
        assertEquals("android", body["platform"])
        assertEquals(DEVICE_ID, body["device_id"])
    }

    @Test
    fun registrationSendsAppVersionOsVersionAndDeviceModel() {
        val rig = Rig()
        rig.platform.device = DeviceInfo("com.acme.app", null, null, null, appVersion = "2.3.1", osVersion = "15", deviceModel = "Pixel 8")
        rig.start()
        val body = rig.server.requests.first().body as Map<*, *>
        assertEquals("2.3.1", body["app_version"])
        assertEquals("15", body["os_version"])
        assertEquals("Pixel 8", body["device_model"])
    }

    @Test
    fun nextLaunchRepeatsTheIdenticalRegistrationAndKeepsTheId() {
        val repeat = Contract.find("POST", "/api/v1/sdk/devices", 200) { ((it.request as Map<*, *>)["token"] as String).startsWith("a1b2") }
        val first = Rig().start()
        first.server.once("^/api/v1/sdk/devices$", 200, fill(repeat.response, mapOf("subscriber_id" to SUBSCRIBER)))
        val second = first.relaunch().start()

        val (a, b) = first.server.of("^/api/v1/sdk/devices$")
        assertEquals(a.body, b.body)
        assertEquals(SUBSCRIBER, second.engine.subscriberId)
    }

    @Test
    fun aNewTokenKeepsTheDeviceIdAndSecret() {
        val rotation = Contract.find("POST", "/api/v1/sdk/devices", 200) { ((it.request as Map<*, *>)["token"] as String).startsWith("0f9e") }
        val rig = Rig().start()
        rig.server.once("^/api/v1/sdk/devices$", 200, fill(rotation.response, mapOf("subscriber_id" to SUBSCRIBER)))
        rig.engine.onPushToken("fresh-fcm-token:APA91b-rotated")
        rig.settle()

        val regs = rig.server.of("^/api/v1/sdk/devices$")
        assertEquals(2, regs.size)
        val body = regs[1].body as Map<*, *>
        assertEquals("fresh-fcm-token:APA91b-rotated", body["token"])
        assertEquals(rig.secret(), body["device_secret"])
        assertEquals(DEVICE_ID, body["device_id"])
        // The rotation example carries exactly these keys besides the platform-specific token.
        assertTrue(body.keys.containsAll((rotation.request as Map<*, *>).keys))
    }

    @Test
    fun generatesASecretTheContractAccepts() {
        val rig = Rig().start()
        val secret = (rig.server.requests.first().body as Map<*, *>)["device_secret"] as String
        assertTrue(Regex("^[A-Za-z0-9_-]{32,128}$").matches(secret))
        assertTrue(secret.toSet().size >= 8)
        assertEquals(43, secret.length)
    }

    // ---- PUT /api/v1/sdk/devices/{id}/identity ----

    @Test
    fun identityBodiesEqualTheContractForLoginWithAndWithoutHashAndLogout() {
        val examples = Contract.exchanges.filter { it.path.endsWith("/identity") && it.status == 200 }
        val (plain, verified, logout) = examples
        val rig = Rig().start()

        val r1 = rig.resultOf(rig.engine.login("user-42"))
        assertEquals(PusheeResult.Success(IdentityResult(SUBSCRIBER, "user-42", false)), r1)
        val hash = (verified.request as Map<*, *>)["identity_hash"] as String
        val r2 = rig.resultOf(rig.engine.login("user-42", hash))
        assertEquals(PusheeResult.Success(IdentityResult(SUBSCRIBER, "user-42", true)), r2)
        rig.resultOf(rig.engine.logout())

        val sent = rig.server.of("/identity$")
        assertEquals(listOf(plain.request, verified.request, logout.request), sent.map { it.body })
        for (s in sent) {
            assertEquals("PUT", s.method)
            assertEquals(fill(plain.path, mapOf("subscriber_id" to SUBSCRIBER)), s.path)
            assertEquals(rig.secret(), s.headers["X-Pushee-Device-Secret"])
            assertEquals(APP_KEY, s.headers["X-Pushee-App-Key"])
        }
    }

    @Test
    fun anIdentity422FailsWithTheFieldNamesAndIsNotRetried() {
        val wrong = Contract.exchanges.first { it.path.endsWith("/identity") && it.status == 422 }
        val rig = Rig().start()
        rig.server.once("/identity$", 422, wrong.response)
        val result = rig.resultOf(rig.engine.login("user-43", "86a7fc2883ace458e6fe1fb45d4672e7a35adc38383b0e1b0870cd6a42d1ddd8"))
        val error = (result as PusheeResult.Failure).error
        assertEquals(PusheeErrorCode.REQUEST_FAILED, error.code)
        assertEquals(422, error.status)
        assertEquals(listOf("identity_hash"), error.fields)
        rig.scheduler.advance(60 * 60_000)
        assertEquals(1, rig.server.of("/identity$").size)
    }

    @Test
    fun aMalformedHashIsRejectedLocally() {
        val rig = Rig().start()
        val result = rig.resultOf(rig.engine.login("user-42", "not-a-hash"))
        assertEquals(PusheeErrorCode.INVALID_ARGUMENT, (result as PusheeResult.Failure).error.code)
        assertTrue(rig.server.of("/identity$").isEmpty())
    }

    // ---- PUT /api/v1/sdk/devices/{id}/tags ----

    @Test
    fun tagBodiesAndAnswersEqualTheContract() {
        val (set, remove) = Contract.exchanges.filter { it.path.endsWith("/tags") && it.status == 200 }
        val rig = Rig().start()
        @Suppress("UNCHECKED_CAST")
        val setTags = (set.request as Map<*, *>)["tags"] as Map<String, Any?>
        val r1 = rig.resultOf(rig.engine.setTags(setTags))
        assertEquals((set.response as Map<*, *>)["tags"], (r1 as PusheeResult.Success).value)

        @Suppress("UNCHECKED_CAST")
        val removeTags = (remove.request as Map<*, *>)["tags"] as Map<String, Any?>
        val r2 = rig.resultOf(rig.engine.setTags(removeTags))
        assertEquals((remove.response as Map<*, *>)["tags"], (r2 as PusheeResult.Success).value)

        val sent = rig.server.of("/tags$")
        assertEquals(listOf(set.request, remove.request), sent.map { it.body })
        assertEquals("PUT", sent[0].method)
        assertEquals(fill(set.path, mapOf("subscriber_id" to SUBSCRIBER)), sent[0].path)
    }

    @Test
    fun reservedTagKeysAreRejectedLocally() {
        val reserved = Contract.exchanges.first { it.path.endsWith("/tags") && it.status == 422 }
        @Suppress("UNCHECKED_CAST")
        val tags = (reserved.request as Map<*, *>)["tags"] as Map<String, Any?>
        val rig = Rig().start()
        val result = rig.resultOf(rig.engine.setTags(tags))
        assertEquals(PusheeErrorCode.INVALID_TAGS, (result as PusheeResult.Failure).error.code)
        assertTrue(rig.server.of("/tags$").isEmpty())
    }

    // ---- POST /api/v1/sdk/events ----

    @Test
    fun aTapSendsTheContractsClickedEventWithTheAction() {
        val example = Contract.find("POST", "/api/v1/sdk/events", 204) { (it.request as Map<*, *>)["type"] == "clicked" }
        val rig = Rig().start()
        val notification = Payload.parse(mapOf("pushee_id" to SUBSCRIBER.reversed()))
        rig.engine.handleOpened(PusheeNotificationOpened(notification, "track"))
        rig.settle()

        val sent = rig.server.of("^/api/v1/sdk/events$").single()
        assertEquals(fill(example.request, mapOf("subscriber_id" to SUBSCRIBER, "notification_id" to SUBSCRIBER.reversed())), sent.body)
        assertEquals(rig.secret(), sent.headers["X-Pushee-Device-Secret"])
    }

    @Test
    fun aForegroundPushSendsReceivedWithoutAction() {
        val example = Contract.find("POST", "/api/v1/sdk/events", 204) { (it.request as Map<*, *>)["type"] == "received" }
        val rig = Rig().start()
        rig.engine.handleReceived(Payload.parse(mapOf("pushee_id" to "01ARZ3NDEKTSV4RRFFQ69G5FAV")))
        rig.settle()
        assertEquals(fill(example.request, mapOf("subscriber_id" to SUBSCRIBER)), rig.server.of("^/api/v1/sdk/events$").single().body)
    }

    // ---- POST /api/v1/sdk/devices/{id}/events ----

    @Test
    fun customEventsAreSentAsTheContractsBatch() {
        val example = Contract.find("POST", "/api/v1/sdk/devices/", 200) { it.path.endsWith("/events") }
        val events = (example.request as Map<*, *>)["events"] as List<*>
        val rig = Rig().start()
        val tasks = events.map { e ->
            val m = e as Map<*, *>
            @Suppress("UNCHECKED_CAST")
            rig.engine.trackEvent(m["name"] as String, m["properties"] as Map<String, Any?>?, (m["value"] as Number?)?.toDouble())
        }
        rig.settle()
        tasks.forEach { assertEquals(PusheeResult.Success(Unit), rig.resultOf(it)) }

        val sent = rig.server.of("/devices/[^/]+/events$").single()
        assertEquals("POST", sent.method)
        assertEquals(fill(example.path, mapOf("subscriber_id" to SUBSCRIBER)), sent.path)
        assertEquals(example.request, sent.body)
    }

    @Test
    fun reservedEventNamesAreRejectedLocally() {
        val reserved = Contract.find("POST", "/api/v1/sdk/devices/", 422) { it.path.endsWith("/events") }
        val name = (((reserved.request as Map<*, *>)["events"] as List<*>).first() as Map<*, *>)["name"] as String
        val rig = Rig().start()
        val result = rig.resultOf(rig.engine.trackEvent(name))
        assertEquals(PusheeErrorCode.INVALID_EVENT, (result as PusheeResult.Failure).error.code)
        assertTrue(rig.server.of("/devices/[^/]+/events$").isEmpty())
    }

    // ---- examples ----

    @Test
    fun parsesTheContractsAndroidPayload() {
        val message = Contract.examples["payload-android"] as Map<*, *>
        @Suppress("UNCHECKED_CAST")
        val data = message["data"] as Map<String, String>
        val block = message["notification"] as Map<*, *>
        val n = Payload.parse(data, block["title"] as String, block["body"] as String)
        assertEquals("01jc5x3k9m2v7n4q8r6t0y1zab", n.notificationId)
        assertEquals("Order shipped", n.title)
        assertEquals("https://cdn.example.com/orders/1042.jpg", n.imageUrl)
        assertEquals(listOf(PusheeAction("track", "Track"), PusheeAction("dismiss", "Dismiss")), n.actions)
        assertEquals(mapOf("order_id" to "1042", "deep_link" to "acme://orders/1042"), n.data)
    }

    @Test
    fun classifiesTheContractsErrorBodies() {
        val limit = classify(402, Contract.examples["subscriber-limit-reached"], null)
        assertEquals("subscriber_limit_reached", (limit as ApiOutcome.Limit).code)
        val rate = classify(429, Contract.examples["rate-limited"], "17")
        assertEquals(17L, (rate as ApiOutcome.Retry).retryAfterSeconds)
        assertTrue(classify(401, Contract.examples["unauthenticated"], null) is ApiOutcome.Unauthenticated)
        assertNull((classify(503, null, "5") as ApiOutcome.Retry).retryAfterSeconds)
    }
}
