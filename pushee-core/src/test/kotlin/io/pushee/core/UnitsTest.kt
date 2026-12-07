package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UnitsTest {
    @Test
    fun jsonRoundTripsAndEscapes() {
        val value = linkedMapOf(
            "s" to "quote \" backslash \\ newline \n tab \t nul \u0000 é",
            "i" to 7L,
            "d" to 9.99,
            "b" to false,
            "n" to null,
            "l" to listOf(1L, "x", emptyMap<String, Any>()),
        )
        assertEquals(value, Json.parse(Json.encode(value)))
        assertEquals("""{"a":7,"b":7.5,"c":[]}""", Json.encode(mapOf("a" to 7.0, "b" to 7.5f, "c" to emptyList<Any>())))
        assertEquals("é ", Json.parse("\"\\u00e9\\u2028\""))
        assertThrows(Json.JsonException::class.java) { Json.parse("{\"a\":1,}") }
        assertThrows(Json.JsonException::class.java) { Json.parse("[1] x") }
        assertThrows(IllegalArgumentException::class.java) { Json.encode(Double.NaN) }
        assertNull(Json.parseOrNull("<html>502</html>"))
    }

    @Test
    fun prettyJsonMatchesJavaScriptsStringify() {
        assertEquals("{\n  \"a\": [\n    1,\n    {}\n  ],\n  \"b\": null\n}", Json.encodePretty(linkedMapOf("a" to listOf(1, emptyMap<String, Any>()), "b" to null)))
    }

    @Test
    fun backoffIsExponentialWithJitterAndCapped() {
        assertEquals(500L, Backoff.delay(0) { 0.0 })
        assertEquals(1000L, Backoff.delay(0) { 1.0 })
        assertEquals(2000L, Backoff.delay(2) { 0.0 })
        assertEquals(Backoff.CAP_MS / 2, Backoff.delay(20) { 0.0 })
        assertEquals(Backoff.CAP_MS, Backoff.delay(99) { 1.0 })
    }

    @Test
    fun retryAfterIsAnIntegerNumberOfSeconds() {
        assertEquals(30L, parseRetryAfter(" 30 "))
        assertNull(parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull(parseRetryAfter("-1"))
        assertNull(parseRetryAfter(null))
    }

    @Test
    fun classifiesStatusCodesByTheRetryTable() {
        assertTrue(classify(201, null, null) is ApiOutcome.Ok)
        assertTrue(classify(204, null, null) is ApiOutcome.Ok)
        assertTrue(classify(500, null, null) is ApiOutcome.Retry)
        assertTrue(classify(401, null, null) is ApiOutcome.Unauthenticated)
        assertEquals("payment_required", (classify(402, null, null) as ApiOutcome.Limit).code)
        val fail = classify(422, mapOf("errors" to mapOf("tags" to listOf("x"))), null) as ApiOutcome.Fail
        assertEquals(listOf("tags"), fail.fields)
        assertEquals(404, (classify(404, null, null) as ApiOutcome.Fail).status)
    }

    @Test
    fun pathSegmentsArePercentEncoded() {
        assertEquals("01jc5x3k9m2v7n4q8r6t0y1zab", ApiClient.segment("01jc5x3k9m2v7n4q8r6t0y1zab"))
        assertEquals("a%2Fb%20c%C3%A9", ApiClient.segment("a/b cé"))
    }

    @Test
    fun validatesTags() {
        val ok = Validation.tags(mapOf("plan" to "pro", "level" to 7, "vip" to true, "old" to null, "ratio" to 0.5))
        assertEquals(5, ok.size)
        fun rejected(tags: Map<String, Any?>) = assertThrows(PusheeException::class.java) { Validation.tags(tags) }.code
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(emptyMap()))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(mapOf("Pushee_x" to "1")))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(mapOf("bad key" to "1")))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(mapOf("k" to "x".repeat(257))))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(mapOf("k" to listOf(1))))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected(mapOf("k" to Double.NaN)))
        assertEquals(PusheeErrorCode.INVALID_TAGS, rejected((0..100).associate { "k$it" to "v" }))
        // Surrounding whitespace does not count against the length (the server trims).
        Validation.tags(mapOf("k" to " " + "x".repeat(256) + " "))
    }

    @Test
    fun validatesCustomEvents() {
        val event = Validation.customEvent("purchase", mapOf("sku" to "A-1", "price" to 9.99), 9.99, "n-1")
        assertEquals(mapOf("name" to "purchase", "properties" to mapOf("sku" to "A-1", "price" to 9.99), "value" to 9.99, "notification" to "n-1"), event)
        assertEquals(mapOf("name" to "level_up"), Validation.customEvent("level_up", emptyMap(), null, null))
        fun rejected(block: () -> Unit) = assertThrows(PusheeException::class.java) { block() }.code
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("pushee_opened", null, null, null) })
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("a b", null, null, null) })
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("e", (0..20).associate { "k$it" to 1 }, null, null) })
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("e", mapOf("k" to mapOf("x" to 1)), null, null) })
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("e", null, 1e10, null) })
        assertEquals(PusheeErrorCode.INVALID_EVENT, rejected { Validation.customEvent("e", null, Double.POSITIVE_INFINITY, null) })
    }

    @Test
    fun generatesContractConformingCredentials() {
        val store = InMemoryStore()
        val creds = Credentials.loadOrCreate(store, { n -> ByteArray(n) { it.toByte() } }, { DEVICE_ID })
        assertTrue(Validation.isDeviceSecret(creds.deviceSecret))
        assertEquals(43, creds.deviceSecret.length)
        assertEquals(DEVICE_ID, creds.deviceId)
        // Stored and stable.
        val again = Credentials.loadOrCreate(store, { error("must not generate") }, { error("must not generate") })
        assertEquals(creds.deviceSecret, again.deviceSecret)
        // A weak secret (fewer than 8 distinct characters) is never produced.
        var calls = 0
        val weakFirst = Credentials.generateSecret { n -> calls++; if (calls == 1) ByteArray(n) else ByteArray(n) { (it * 7).toByte() } }
        assertTrue(Validation.isDeviceSecret(weakFirst))
        assertEquals(2, calls)
    }

    @Test
    fun base64urlMatchesTheStandardEncoding() {
        val bytes = ByteArray(32) { (it * 37 + 11).toByte() }
        val expected = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        assertEquals(expected, Credentials.base64url(bytes))
    }

    @Test
    fun payloadIgnoresFcmKeysAndMalformedActions() {
        val n = Payload.parse(mapOf("pushee_id" to "n-1", "google.message_id" to "x", "from" to "123", "collapse_key" to "c", "k" to "v", "pushee_actions" to "not json"))
        assertEquals(mapOf("k" to "v"), n.data)
        assertTrue(n.actions.isEmpty())
        assertEquals(listOf(PusheeAction("a", "A")), Payload.actions("""[{"id":"a","title":"A"},{"id":""},7]"""))
        assertNull(Payload.parse(mapOf("k" to "v")).notificationId)
    }

    @Test
    fun tasksCompleteOnceAndNotifyLateListeners() {
        val task = PusheeTask<Int>(DirectExecutor)
        val seen = ArrayList<PusheeResult<Int>>()
        task.onComplete { seen.add(it) }
        task.succeed(1)
        task.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "late"))
        task.onComplete { seen.add(it) }
        assertEquals(listOf<PusheeResult<Int>>(PusheeResult.Success(1), PusheeResult.Success(1)), seen)
        assertFalse(PusheeTask.failed<Int>(PusheeException(PusheeErrorCode.NOT_INITIALIZED, "x")).let { it.isComplete.not() })
    }
}
