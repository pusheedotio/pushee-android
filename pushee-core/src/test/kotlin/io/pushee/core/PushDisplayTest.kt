package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Push options in the payload: launch URL, silent push, large icon and grouping. */
class PushDisplayTest {
    // ---- launch URL ----

    @Test
    fun launchUrlIsParsedAndKeptInData() {
        val n = Payload.parse(mapOf("pushee_id" to "n-1", "pushee_url" to " https://acme.test/orders/1 ", "k" to "v"))
        assertEquals("https://acme.test/orders/1", n.launchUrl)
        assertEquals(mapOf("pushee_url" to " https://acme.test/orders/1 ", "k" to "v"), n.data)
        assertNull(Payload.parse(mapOf("pushee_id" to "n-1")).launchUrl)
        assertNull(Payload.parse(mapOf("pushee_url" to "  ")).launchUrl)
    }

    @Test
    fun otherPusheeKeysStayOutOfData() {
        val n = Payload.parse(
            mapOf(
                "pushee_id" to "n-1", "pushee_silent" to "true", "pushee_large_icon" to "ic_big",
                "pushee_group" to "g", "pushee_group_summary" to "s", "pushee_image" to "https://x.test/i.png",
            ),
        )
        assertEquals(emptyMap<String, String>(), n.data)
    }

    @Test
    fun safeLaunchUrlsAreOpened() {
        listOf(
            "https://acme.test/orders/1042?ref=push#top",
            "http://acme.test",
            "HTTPS://ACME.TEST/x",
            "acme://orders/1042",
            "mailto:help@acme.test",
            "tel:+491234",
            "market://details?id=com.acme",
        ).forEach { assertEquals(it, LaunchUrl.safe(it)) }
        assertEquals("https://acme.test", LaunchUrl.safe("  https://acme.test  "))
    }

    @Test
    fun unsafeLaunchUrlsAreRefused() {
        listOf(
            null, "", "   ",
            "javascript:alert(1)", "JavaScript:alert(1)", " javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///data/data/com.acme/shared_prefs/x.xml",
            "content://com.acme.provider/secret",
            "intent://scan/#Intent;scheme=zxing;end",
            "vbscript:msgbox", "about:blank", "blob:https://acme.test/1",
            "https://", "https:///path", "https://user:pass@acme.test/",
            "/relative/path", "orders/1042", "not a url", "https://acme.test/a b", "https://acme.test/\nx",
            "acme:", "http://[::1", "1http://acme.test",
        ).forEach { assertNull("should refuse: $it", LaunchUrl.safe(it)) }
    }

    @Test
    fun onlyABodyTapOpensTheUrlAndOnlyWhenEnabled() {
        val n = Payload.parse(mapOf("pushee_id" to "n-1", "pushee_url" to "https://acme.test/x"))
        assertEquals("https://acme.test/x", LaunchUrl.toOpen(PusheeNotificationOpened(n, null), openLaunchUrl = true))
        assertNull(LaunchUrl.toOpen(PusheeNotificationOpened(n, "track"), openLaunchUrl = true))
        assertNull(LaunchUrl.toOpen(PusheeNotificationOpened(n, null), openLaunchUrl = false))
        val unsafe = Payload.parse(mapOf("pushee_id" to "n-1", "pushee_url" to "javascript:alert(1)"))
        assertEquals("javascript:alert(1)", unsafe.launchUrl)
        assertNull(LaunchUrl.toOpen(PusheeNotificationOpened(unsafe, null), openLaunchUrl = true))
        assertNull(LaunchUrl.toOpen(PusheeNotificationOpened(Payload.parse(mapOf("pushee_id" to "n-1")), null), openLaunchUrl = true))
    }

    @Test
    fun anOpenWithALaunchUrlIsStillReportedAsClicked() {
        val rig = Rig().start()
        val n = Payload.parse(mapOf("pushee_id" to "n-7", "pushee_url" to "https://acme.test/x"))
        rig.engine.handleOpened(PusheeNotificationOpened(n, null))
        rig.settle()
        val sent = rig.server.of("^/api/v1/sdk/events$").single().body as Map<*, *>
        assertEquals("clicked", sent["type"])
        assertEquals("n-7", sent["notification"])
    }

    // ---- silent ----

    @Test
    fun silentPushesAreDetected() {
        assertTrue(Payload.parse(mapOf("pushee_id" to "n-1", "pushee_silent" to "true")).silent)
        assertTrue(Payload.isSilent(mapOf("pushee_silent" to "TRUE")))
        assertFalse(Payload.parse(mapOf("pushee_id" to "n-1")).silent)
        assertFalse(Payload.isSilent(mapOf("pushee_silent" to "false")))
        assertFalse(Payload.isSilent(mapOf("pushee_silent" to "1")))
    }

    @Test
    fun aSilentPushReachesTheReceivedListenerAndIsReportedAsToday() {
        val rig = Rig().start()
        val seen = ArrayList<PusheeNotification>()
        rig.engine.addNotificationReceivedListener { seen.add(it) }
        rig.engine.handleReceived(Payload.parse(mapOf("pushee_id" to "n-9", "pushee_silent" to "true", "sync" to "inbox")))
        rig.settle()
        assertEquals(1, seen.size)
        assertTrue(seen.single().silent)
        assertEquals(mapOf("sync" to "inbox"), seen.single().data)
        assertEquals("received", (rig.server.of("^/api/v1/sdk/events$").single().body as Map<*, *>)["type"])
    }

    // ---- large icon and group ----

    @Test
    fun largeIconIsAResourceNameOrAnHttpsUrl() {
        assertEquals(PusheeLargeIcon.Resource("ic_order"), PusheeLargeIcon.parse("ic_order"))
        assertEquals(PusheeLargeIcon.Resource("Avatar_2"), PusheeLargeIcon.parse(" Avatar_2 "))
        assertEquals(PusheeLargeIcon.Remote("https://cdn.acme.test/a.png"), PusheeLargeIcon.parse("https://cdn.acme.test/a.png"))
        assertEquals(PusheeLargeIcon.Remote("HTTPS://cdn.acme.test/a.png"), PusheeLargeIcon.parse("HTTPS://cdn.acme.test/a.png"))
        listOf(null, "", "http://cdn.acme.test/a.png", "https://", "ic-order", "res/drawable/ic", "2icon", "file:///a.png")
            .forEach { assertNull("should refuse: $it", PusheeLargeIcon.parse(it)) }
    }

    @Test
    fun groupAndSummaryAreParsed() {
        val d = AndroidDisplay.parse(mapOf("pushee_large_icon" to "ic_order", "pushee_group" to "orders", "pushee_group_summary" to "3 new orders"))
        assertEquals(AndroidDisplay(PusheeLargeIcon.Resource("ic_order"), "orders", "3 new orders"), d)
        assertEquals(("pushee_group:orders").hashCode(), d.summaryId)
        assertEquals(AndroidDisplay.summaryId("orders"), AndroidDisplay.parse(mapOf("pushee_group" to "orders")).summaryId)
        // A summary without a group means nothing.
        assertEquals(AndroidDisplay(null, null, null), AndroidDisplay.parse(mapOf("pushee_group_summary" to "x", "pushee_group" to " ")))
        assertNull(AndroidDisplay.parse(emptyMap()).summaryId)
    }

    @Test
    fun aSummaryIsNeededFromTheSecondNotification() {
        assertFalse(AndroidDisplay.needsSummary(0))
        assertFalse(AndroidDisplay.needsSummary(1))
        assertTrue(AndroidDisplay.needsSummary(2))
    }
}
