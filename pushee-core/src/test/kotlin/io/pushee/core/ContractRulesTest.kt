package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * Replays contract-rules.json, the SDK contract fixture shared by every Pushee SDK (canonical copy:
 * sdks/contract/fixtures in the monorepo, refreshed with `node sdks/contract/sync.mjs`; the server
 * replays the same cases against the real API): the retry classification, the tag and custom event
 * checks, the FCM payload parsing and the launch URL safety check.
 */
class ContractRulesTest {
    @Suppress("UNCHECKED_CAST")
    private val rules: Map<String, Any?> by lazy {
        val file = File(System.getProperty("pushee.rules") ?: "src/test/resources/contract-rules.json")
        Json.parse(file.readText()) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun cases(section: String): List<Map<String, Any?>> =
        (rules[section] as Map<String, Any?>)["cases"] as List<Map<String, Any?>>

    @Test
    fun classifiesEveryStatusLikeTheRetryTable() {
        for (case in cases("retry")) {
            val name = case["name"] as String
            val status = (case["status"] as Number?)?.toInt()
            val outcome = if (status == null) {
                ApiClient("pk_test", HttpTransport { throw IOException("offline") }).send(ApiRequest("POST", "/api/v1/sdk/ping"))
            } else {
                val body = (case["body_example"] as String?)?.let { Contract.examples[it] }
                classify(status, body, case["retry_after"] as String?)
            }
            val kind = when (outcome) {
                is ApiOutcome.Ok -> "success"
                is ApiOutcome.Retry -> "retry"
                is ApiOutcome.Unauthenticated -> "unauthenticated"
                is ApiOutcome.Limit -> "plan_limit"
                is ApiOutcome.Fail -> "fail"
            }
            assertEquals(name, case["outcome"], kind)
            if (outcome is ApiOutcome.Retry && case.containsKey("retry_after_seconds")) {
                assertEquals(name, (case["retry_after_seconds"] as Number?)?.toLong(), outcome.retryAfterSeconds)
            }
            if (outcome is ApiOutcome.Limit) assertEquals(name, case["code"], outcome.code)
        }
    }

    @Test
    fun checksTagsLikeTheServer() {
        for (case in cases("tags")) {
            @Suppress("UNCHECKED_CAST")
            val tags = case["tags"] as Map<String, Any?>
            assertValidity(case["name"] as String, case["valid"] as Boolean, PusheeErrorCode.INVALID_TAGS) { Validation.tags(tags) }
        }
    }

    @Test
    fun checksCustomEventsLikeTheServer() {
        for (case in cases("events")) {
            @Suppress("UNCHECKED_CAST")
            val event = case["event"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val properties = event["properties"] as Map<String, Any?>?
            val value = (event["value"] as Number?)?.toDouble()
            assertValidity(case["name"] as String, case["valid"] as Boolean, PusheeErrorCode.INVALID_EVENT) {
                Validation.customEvent(event["name"] as String, properties, value, null)
            }
        }
    }

    @Test
    fun parsesEveryFcmPayloadIntoTheExpectedNotification() {
        for (case in cases("payloads")) {
            val name = case["name"] as String
            @Suppress("UNCHECKED_CAST")
            val message = case["android"] as Map<String, Any?>
            val shown = message["notification"] as Map<*, *>?
            val data = (message["data"] as Map<*, *>).entries.associate { (k, v) -> k as String to v as String? }
            val parsed = Payload.parse(data, shown?.get("title") as String?, shown?.get("body") as String?)

            @Suppress("UNCHECKED_CAST")
            val expect = case["expect"] as Map<String, Any?>
            assertEquals(name, expect["notification_id"], parsed.notificationId)
            assertEquals(name, expect["title"], parsed.title)
            assertEquals(name, expect["body"], parsed.body)
            assertEquals(name, expect["image"], parsed.imageUrl)
            assertEquals(
                name,
                (expect["actions"] as List<*>).map { val a = it as Map<*, *>; PusheeAction(a["id"] as String, a["title"] as String) },
                parsed.actions,
            )
            assertEquals(name, expect["launch_url"], parsed.launchUrl)
            assertEquals(name, expect["silent"], parsed.silent)
            for ((key, value) in expect["data"] as Map<*, *>) {
                assertEquals("$name: data.$key", value, parsed.data[key])
            }
        }
    }

    @Test
    fun opensOnlySafeLaunchUrls() {
        for (case in cases("launch_urls")) {
            val url = case["url"] as String
            if (case["safe"] == true) assertNotNull(url, LaunchUrl.safe(url)) else assertNull(url, LaunchUrl.safe(url))
        }
    }

    private fun assertValidity(name: String, valid: Boolean, code: PusheeErrorCode, check: () -> Unit) {
        try {
            check()
            if (!valid) fail("$name: accepted, but the server answers 422")
        } catch (e: PusheeException) {
            if (valid) fail("$name: rejected (${e.message}), but the server accepts it")
            assertEquals(name, code, e.code)
        }
    }

    @Test
    fun theFixtureCoversEverySection() {
        for (section in listOf("retry", "tags", "events", "payloads", "launch_urls")) {
            assertTrue(section, cases(section).isNotEmpty())
        }
    }
}
