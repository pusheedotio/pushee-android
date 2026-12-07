package io.pushee.core

/** What a button of an in-app message does. Every action also closes the message. */
public sealed class PusheeInAppAction {
    public object Dismiss : PusheeInAppAction() {
        override fun toString(): String = "Dismiss"
    }

    /** An `http`/`https` URL, opened outside the app. */
    public data class OpenUrl(val url: String) : PusheeInAppAction()

    /** A URL for the app's own URL handling (any scheme except `javascript`, `data`, `file`). */
    public data class DeepLink(val url: String) : PusheeInAppAction()

    /** Asks for notification permission (`Pushee.requestPermission`). */
    public object RequestPushPermission : PusheeInAppAction() {
        override fun toString(): String = "RequestPushPermission"
    }

    /** Sets a tag through the tags endpoint. [value] is a String, Long, Double or Boolean. */
    public data class SetTag(val key: String, val value: Any) : PusheeInAppAction()

    /** Reported locally as an `event` trigger (`inAppMessages.triggerEvent(name)`). */
    public data class TrackEvent(val name: String) : PusheeInAppAction()
}

/** A button tap on an in-app message, passed to the click listener before the SDK performs the action. */
public data class PusheeInAppClick(val messageId: String, val buttonId: String, val action: PusheeInAppAction)

/** Called on the main thread for a button tap, before the SDK performs the button's action. */
public fun interface PusheeInAppClickListener {
    public fun onClick(click: PusheeInAppClick)
}

/** One message of `GET /api/v1/sdk/devices/{id}/in-app-messages`, already checked to be displayable. */
@InternalPusheeApi
public data class InAppMessage(
    val id: String,
    val priority: Int,
    val triggers: List<InAppCondition>,
    val frequency: InAppFrequency,
    /** Epoch milliseconds, `null` for an open window. */
    val startsAt: Long?,
    val endsAt: Long?,
    val content: InAppContent,
    /** What the server knows: impressions this device reported, and the last one (epoch ms). */
    val serverShownCount: Int,
    val serverLastShownAt: Long?,
)

@InternalPusheeApi
public enum class InAppTriggerOp(public val wireName: String) {
    EQ("eq"), NEQ("neq"), GT("gt"), LT("lt"), EXISTS("exists");

    public companion object {
        public fun fromWire(value: String?): InAppTriggerOp? = entries.firstOrNull { it.wireName == value }
    }
}

@InternalPusheeApi
public sealed class InAppCondition {
    public object SessionStart : InAppCondition()
    public data class Event(val name: String) : InAppCondition()

    /** [value] is a String, Long, Double or Boolean; `null` only for `exists`. */
    public data class Trigger(val key: String, val op: InAppTriggerOp, val value: Any?) : InAppCondition()
    public data class SessionTime(val seconds: Int) : InAppCondition()
}

@InternalPusheeApi
public data class InAppFrequency(val kind: Kind, val hours: Int?, val maxTimes: Int?) {
    public enum class Kind(public val wireName: String) {
        ONCE("once"), EVERY_SESSION("every_session"), INTERVAL("interval");

        public companion object {
            public fun fromWire(value: String?): Kind? = entries.firstOrNull { it.wireName == value }
        }
    }
}

@InternalPusheeApi
public enum class InAppLayout(public val wireName: String) {
    MODAL("modal"), BANNER_TOP("banner_top"), BANNER_BOTTOM("banner_bottom"), FULLSCREEN("fullscreen"), CARD("card");

    public val isBanner: Boolean get() = this == BANNER_TOP || this == BANNER_BOTTOM

    public companion object {
        public fun fromWire(value: String?): InAppLayout? = entries.firstOrNull { it.wireName == value }
    }
}

/** Colors as Android color ints (`0xAARRGGBB`). Missing keys get the contract's defaults. */
@InternalPusheeApi
public data class InAppColors(
    val background: Int = 0xFFFFFFFF.toInt(),
    val text: Int = 0xFF111827.toInt(),
    val buttonBackground: Int = 0xFF4F46E5.toInt(),
    val buttonText: Int = 0xFFFFFFFF.toInt(),
    val overlay: Int = 0x80000000.toInt(),
) {
    public companion object {
        public val DEFAULT: InAppColors = InAppColors()

        /** `#RRGGBB` or `#RRGGBBAA` as `0xAARRGGBB`; `null` for anything else. */
        public fun parse(hex: String?): Int? {
            if (hex == null || !hex.startsWith("#")) return null
            val digits = hex.substring(1)
            if ((digits.length != 6 && digits.length != 8) || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            val value = digits.toLong(16)
            val rgba = if (digits.length == 6) (value shl 8) or 0xFF else value
            return (((rgba and 0xFF) shl 24) or (rgba ushr 8)).toInt()
        }
    }
}

@InternalPusheeApi
public data class InAppButton(val id: String, val label: String, val style: Style, val action: PusheeInAppAction) {
    public enum class Style { PRIMARY, SECONDARY }
}

@InternalPusheeApi
public data class InAppContent(
    val layout: InAppLayout,
    val title: String?,
    val body: String?,
    /** Always `https`. */
    val imageUrl: String?,
    val colors: InAppColors,
    /** `null`: [colors] in dark mode too. */
    val darkColors: InAppColors?,
    val buttons: List<InAppButton>,
    val closeButton: Boolean,
    val dismissAfterSeconds: Int?,
)

/**
 * Lenient reading of the list: a message with an unknown layout, trigger, frequency or action type
 * (or otherwise unreadable) is skipped, the rest of the list stays usable (newer servers may add kinds).
 */
@InternalPusheeApi
public object InAppDecoder {
    /** `null` when the body is not a `{"messages": [...]}` object at all. */
    public fun decodeList(body: Any?): List<InAppMessage>? {
        val list = (body as? Map<*, *>)?.get("messages") as? List<*> ?: return null
        return list.mapNotNull { (it as? Map<*, *>)?.let(::message) }
    }

    public fun message(json: Map<*, *>): InAppMessage? {
        val id = string(json["id"]) ?: return null
        val rawTriggers = json["triggers"] as? List<*> ?: return null
        val frequency = (json["frequency"] as? Map<*, *>)?.let(::frequency) ?: return null
        val content = (json["content"] as? Map<*, *>)?.let(::content) ?: return null
        val triggers = rawTriggers.map { raw -> (raw as? Map<*, *>)?.let(::condition) ?: return null }
        // A date that is present but unreadable must not widen the window: skip the message.
        val startsAt = optionalDate(json["starts_at"]) ?: return null
        val endsAt = optionalDate(json["ends_at"]) ?: return null
        val state = json["state"] as? Map<*, *>
        val lastShown = optionalDate(state?.get("last_shown_at")) ?: return null
        return InAppMessage(
            id = id,
            priority = int(json["priority"]) ?: 0,
            triggers = triggers,
            frequency = frequency,
            startsAt = startsAt.value,
            endsAt = endsAt.value,
            content = content,
            serverShownCount = maxOf(0, int(state?.get("shown_count")) ?: 0),
            serverLastShownAt = lastShown.value,
        )
    }

    public fun condition(json: Map<*, *>): InAppCondition? = when (json["type"]) {
        "session_start" -> InAppCondition.SessionStart
        "event" -> string(json["name"])?.let { InAppCondition.Event(it) }
        "trigger" -> {
            val key = string(json["key"])
            val op = InAppTriggerOp.fromWire(json["op"] as? String)
            when {
                key == null || op == null -> null
                op == InAppTriggerOp.EXISTS -> InAppCondition.Trigger(key, op, null)
                else -> tagValue(json["value"])?.let { InAppCondition.Trigger(key, op, it) }
            }
        }
        "session_time" -> int(json["seconds"])?.takeIf { it >= 0 }?.let { InAppCondition.SessionTime(it) }
        else -> null
    }

    public fun frequency(json: Map<*, *>): InAppFrequency? {
        val kind = InAppFrequency.Kind.fromWire(json["type"] as? String) ?: return null
        val hours = int(json["hours"])
        if (kind == InAppFrequency.Kind.INTERVAL && (hours ?: 0) < 1) return null
        return InAppFrequency(kind, hours, int(json["max_times"])?.takeIf { it >= 1 })
    }

    public fun content(json: Map<*, *>): InAppContent? {
        val layout = InAppLayout.fromWire(json["layout"] as? String) ?: return null
        val buttons = ((json["buttons"] as? List<*>) ?: emptyList<Any?>()).map { raw -> (raw as? Map<*, *>)?.let(::button) ?: return null }
        val title = string(json["title"])
        val body = string(json["body"])
        val imageUrl = string(json["image_url"])?.takeIf { scheme(it) == "https" }
        if (title == null && body == null && imageUrl == null) return null
        return InAppContent(
            layout = layout,
            title = title,
            body = body,
            imageUrl = imageUrl,
            colors = colors(json["colors"]) ?: InAppColors.DEFAULT,
            darkColors = colors(json["dark_colors"]),
            buttons = buttons.take(3),
            closeButton = json["close_button"] as? Boolean ?: true,
            dismissAfterSeconds = int(json["dismiss_after_seconds"])?.takeIf { it >= 1 },
        )
    }

    public fun button(json: Map<*, *>): InAppButton? {
        val id = string(json["id"]) ?: return null
        val label = string(json["label"]) ?: return null
        val action = (json["action"] as? Map<*, *>)?.let(::action) ?: return null
        val style = if (json["style"] == "secondary") InAppButton.Style.SECONDARY else InAppButton.Style.PRIMARY
        return InAppButton(id, label, style, action)
    }

    public fun action(json: Map<*, *>): PusheeInAppAction? = when (json["type"]) {
        "dismiss" -> PusheeInAppAction.Dismiss
        "open_url" -> string(json["url"])?.takeIf { scheme(it) == "https" || scheme(it) == "http" }?.let { PusheeInAppAction.OpenUrl(it) }
        "deep_link" -> string(json["url"])?.takeIf { url ->
            val s = scheme(url)
            s != null && s !in setOf("javascript", "data", "file")
        }?.let { PusheeInAppAction.DeepLink(it) }
        "request_push_permission" -> PusheeInAppAction.RequestPushPermission
        "set_tag" -> {
            val key = string(json["key"])
            val value = tagValue(json["value"])
            if (key == null || value == null) null else PusheeInAppAction.SetTag(key, value)
        }
        "track_event" -> string(json["name"])?.let { PusheeInAppAction.TrackEvent(it) }
        else -> null
    }

    public fun colors(raw: Any?): InAppColors? {
        val json = raw as? Map<*, *> ?: return null
        val d = InAppColors.DEFAULT
        fun read(key: String, fallback: Int) = InAppColors.parse(json[key] as? String) ?: fallback
        return InAppColors(
            background = read("background", d.background),
            text = read("text", d.text),
            buttonBackground = read("button_background", d.buttonBackground),
            buttonText = read("button_text", d.buttonText),
            overlay = read("overlay", d.overlay),
        )
    }

    /** A trigger or tag value: String, Long (whole numbers), Double or Boolean. */
    public fun tagValue(raw: Any?): Any? = when (raw) {
        is String, is Boolean -> raw
        is Long, is Int, is Short, is Byte -> (raw as Number).toLong()
        is Number -> {
            val d = raw.toDouble()
            when {
                !d.isFinite() -> null
                d == Math.rint(d) && kotlin.math.abs(d) < 1e15 -> d.toLong()
                else -> d
            }
        }
        else -> null
    }

    // ---- JSON helpers ----

    private fun string(raw: Any?): String? = (raw as? String)?.takeIf { it.isNotEmpty() }

    private fun int(raw: Any?): Int? {
        if (raw !is Number) return null
        val d = raw.toDouble()
        if (!d.isFinite() || d != Math.rint(d) || kotlin.math.abs(d) > Int.MAX_VALUE) return null
        return d.toInt()
    }

    private fun scheme(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        val s = url.substring(0, colon)
        if (!s[0].isLetter() || !s.all { it.isLetterOrDigit() || it in "+-." }) return null
        return s.lowercase()
    }

    /** A value that may be absent. */
    private class Optional<T>(val value: T?)

    /** `Optional(null)` for null or absent, `Optional(ms)` for a readable timestamp, `null` for anything else. */
    private fun optionalDate(raw: Any?): Optional<Long>? {
        if (raw == null) return Optional(null)
        val ms = (raw as? String)?.let(::parseDate) ?: return null
        return Optional(ms)
    }

    private val ISO = Regex("""^(\d{4})-(\d{2})-(\d{2})[Tt ](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?([Zz]|[+-]\d{2}:?\d{2})$""")

    /**
     * ISO-8601 / RFC 3339 with an offset (`2026-12-07T10:00:00Z`, `...00.123456+01:00`) as epoch
     * milliseconds. Hand-written: java.time needs API 26 (or desugaring), the SDK supports 23.
     */
    public fun parseDate(text: String): Long? {
        val m = ISO.matchEntire(text) ?: return null
        val g = m.groupValues
        val year = g[1].toInt()
        val month = g[2].toInt()
        val day = g[3].toInt()
        val hour = g[4].toInt()
        val minute = g[5].toInt()
        val second = g[6].toInt()
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
        val millis = if (g[7].isEmpty()) 0 else g[7].padEnd(3, '0').take(3).toInt()
        val zone = g[8]
        val offsetMinutes = if (zone.equals("Z", ignoreCase = true)) 0 else {
            val digits = zone.substring(1).replace(":", "")
            val total = digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()
            if (zone[0] == '-') -total else total
        }
        val days = daysFromCivil(year, month, day)
        val seconds = days * 86_400L + hour * 3_600L + minute * 60L + second - offsetMinutes * 60L
        return seconds * 1000 + millis
    }

    /** Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }
}

/** The answer of `GET /api/v1/sdk/devices/{id}/in-app-messages` (see `PusheeEngine.fetchInAppMessages`). */
@InternalPusheeApi
public sealed class InAppFetch {
    /** `200`: the parsed body (decode with [InAppDecoder.decodeList]) and its `ETag`. */
    public class Modified(public val body: Any?, public val etag: String?, public val subscriberId: String) : InAppFetch()

    /** `304`: the cached list is current. */
    public class NotModified(public val subscriberId: String) : InAppFetch()

    /** No subscriber yet, or no consent: fetch once the device is registered. */
    public object NotRegistered : InAppFetch()

    /** Network error, 5xx, 429, 401 after re-registering, any other error: use the cached list. */
    public object Failed : InAppFetch()
}
