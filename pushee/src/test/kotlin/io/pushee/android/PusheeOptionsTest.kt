package io.pushee.android

import io.pushee.core.PusheeErrorCode
import io.pushee.core.PusheeLogLevel
import io.pushee.core.PusheeResult
import io.pushee.core.DirectExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PusheeOptionsTest {
    @Test
    fun builderMatchesTheKotlinDefaults() {
        val built = PusheeOptions.Builder("pk_x").build()
        val kotlin = PusheeOptions(appKey = "pk_x")
        assertEquals(kotlin, built.copy(foregroundNotificationFilter = kotlin.foregroundNotificationFilter))
        assertEquals(PusheeLogLevel.WARN, built.logLevel)
        assertFalse(built.consentRequired)
        assertTrue(built.openLaunchUrl)
        assertTrue(kotlin.openLaunchUrl)
    }

    @Test
    fun builderSetsEveryOption() {
        val o = PusheeOptions.Builder("pk_x").appIdentifier("com.acme").consentRequired(true).logLevel(PusheeLogLevel.DEBUG)
            .openLaunchUrl(false).build()
        assertEquals(listOf("com.acme", true, PusheeLogLevel.DEBUG, false), listOf(o.appIdentifier, o.consentRequired, o.logLevel, o.openLaunchUrl))
    }

    @Test
    fun callsBeforeInitFailWithNotInitialized() {
        var result: PusheeResult<Map<String, String>>? = null
        Pushee.setTags(mapOf("plan" to "pro")).onComplete(DirectExecutor) { result = it }
        assertEquals(PusheeErrorCode.NOT_INITIALIZED, (result as PusheeResult.Failure).error.code)
        assertFalse(Pushee.isInitialized)
    }
}
