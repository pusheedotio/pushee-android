package io.pushee.core

import java.net.URI

/** Decides whether a push's launch URL may be handed to the system (`Intent.ACTION_VIEW`). */
public object LaunchUrl {
    /** Schemes that are never opened: they run code, read local files or reach into other apps. */
    private val REFUSED_SCHEMES = setOf(
        "javascript", "vbscript", "data", "file", "content", "about", "blob", "filesystem", "intent", "android-app", "jar",
    )
    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")

    /**
     * The URL to open, or `null` when it must not be opened: empty, unparsable, relative, a refused
     * scheme (`javascript:`, `data:`, `file:`, `content:`, `intent:`, ...), `http(s)` without a host
     * or with credentials. Any other scheme is a deep link and is handed to the system.
     */
    public fun safe(raw: String?): String? {
        val url = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (url.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (!SCHEME.matches(scheme) || scheme in REFUSED_SCHEMES) return null
        if (scheme == "http" || scheme == "https") {
            if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null) return null
        } else if (uri.isOpaque && uri.rawSchemeSpecificPart.isNullOrEmpty()) {
            return null
        }
        return url
    }

    /**
     * The URL the SDK opens for a tap: only for a tap on the notification body (`actionId == null`),
     * only when [openLaunchUrl] is on and only a [safe] URL. `null`: open the app as before.
     */
    public fun toOpen(event: PusheeNotificationOpened, openLaunchUrl: Boolean): String? {
        if (!openLaunchUrl || event.actionId != null) return null
        return safe(event.notification.launchUrl)
    }
}

/** `pushee_large_icon`: a drawable resource name of the app or an https URL. */
public sealed class PusheeLargeIcon {
    /** Resolved with `resources.getIdentifier(name, "drawable", packageName)`. */
    public data class Resource(val name: String) : PusheeLargeIcon()

    /** Downloaded with a short timeout, like `pushee_image`. */
    public data class Remote(val url: String) : PusheeLargeIcon()

    public companion object {
        private val RESOURCE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        /** `null` for an empty value, an http (not https) URL or anything that is not a resource name. */
        public fun parse(raw: String?): PusheeLargeIcon? {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (value.regionMatches(0, "https://", 0, 8, ignoreCase = true)) {
                return if (value.length > 8 && value.none { it.isWhitespace() }) Remote(value) else null
            }
            return if (RESOURCE_NAME.matches(value)) Resource(value) else null
        }
    }
}

/**
 * What the SDK applies when it builds an Android notification itself (foreground): the large icon,
 * the group key and the group summary text. FCM cannot show these for notifications it displays.
 */
public data class AndroidDisplay(
    val largeIcon: PusheeLargeIcon?,
    /** `setGroup()` key; `null` when the push is not grouped. */
    val group: String?,
    /** Text of the summary notification; only with a [group]. */
    val groupSummary: String?,
) {
    /** The summary notification's id: stable per group, so later pushes replace it. */
    public val summaryId: Int? get() = group?.let { summaryId(it) }

    public companion object {
        /** Reads `pushee_large_icon`, `pushee_group` and `pushee_group_summary` from the FCM data map. */
        public fun parse(data: Map<String, String?>): AndroidDisplay {
            val group = data[Payload.KEY_GROUP]?.trim()?.takeIf { it.isNotEmpty() }
            return AndroidDisplay(
                largeIcon = PusheeLargeIcon.parse(data[Payload.KEY_LARGE_ICON]),
                group = group,
                groupSummary = if (group == null) null else data[Payload.KEY_GROUP_SUMMARY]?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        public fun summaryId(group: String): Int = ("pushee_group:$group").hashCode()

        /** A summary is posted once the group has more than one active (non-summary) notification. */
        public fun needsSummary(activeInGroup: Int): Boolean = activeInGroup > 1
    }
}
