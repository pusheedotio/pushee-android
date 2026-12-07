package io.pushee.core

/**
 * Client-side checks of the contract's rules, so an obviously wrong call fails at once instead of
 * as a 422 after a network round trip (and, for custom events, never takes a whole batch down).
 * The server stays the authority.
 */
public object Validation {
    public const val MAX_TAGS_PER_REQUEST: Int = 100
    public const val TAG_VALUE_MAX_LENGTH: Int = 256
    public const val EXTERNAL_ID_MAX_LENGTH: Int = 255
    public const val MAX_EVENTS_PER_REQUEST: Int = 50
    public const val MAX_EVENT_PROPERTIES: Int = 20
    public const val EVENT_PROPERTY_VALUE_MAX_LENGTH: Int = 256
    public const val MAX_EVENT_VALUE: Double = 1_000_000_000.0

    private val KEY = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    private val HASH = Regex("^[0-9a-fA-F]{64}$")
    private val SECRET = Regex("^[A-Za-z0-9_-]{32,128}$")
    private val DEVICE_ID = Regex("^[A-Za-z0-9-]{8,64}$")

    /**
     * Tags: 1 to 100 keys of `[A-Za-z0-9_.:-]{1,64}`, not starting with `pushee_`; values are
     * strings (at most 256 characters after trimming, no NUL), finite numbers, booleans or null
     * (null removes). Returns a copy safe to queue.
     */
    public fun tags(tags: Map<String, Any?>): Map<String, Any?> {
        if (tags.isEmpty()) throw invalidTags("At least one tag is required.")
        if (tags.size > MAX_TAGS_PER_REQUEST) throw invalidTags("At most $MAX_TAGS_PER_REQUEST tags per call.")
        val copy = LinkedHashMap<String, Any?>()
        for ((key, value) in tags) {
            if (!KEY.matches(key)) throw invalidTags("Tag keys are 1 to 64 characters from A-Z, a-z, 0-9, _ . : -")
            if (key.lowercase().startsWith("pushee_")) throw invalidTags("Tag keys starting with pushee_ are reserved.")
            copy[key] = when (value) {
                null, is Boolean -> value
                is Number -> finiteNumber(value) ?: throw invalidTags("Tag values must be finite numbers.")
                is String -> {
                    if (value.trim().length > TAG_VALUE_MAX_LENGTH) throw invalidTags("Tag values are at most $TAG_VALUE_MAX_LENGTH characters.")
                    if (value.contains('\u0000')) throw invalidTags("Tag values may not contain NUL bytes.")
                    value
                }
                else -> throw invalidTags("Tag values are strings, numbers, booleans or null.")
            }
        }
        return copy
    }

    /** External id for login: 1 to 255 characters, no control characters. */
    public fun externalId(externalId: String): String {
        if (externalId.isBlank()) throw invalidArgument("login() needs a non-empty external id; use logout() to clear it.")
        if (externalId.length > EXTERNAL_ID_MAX_LENGTH) throw invalidArgument("The external id is at most $EXTERNAL_ID_MAX_LENGTH characters.")
        if (externalId.any { it.isISOControl() }) throw invalidArgument("The external id may not contain control characters.")
        return externalId
    }

    public fun isIdentityHash(value: String?): Boolean = value != null && HASH.matches(value)

    public fun identityHash(value: String?): String? {
        if (value == null) return null
        if (!HASH.matches(value)) throw invalidArgument("identityHash must be 64 hexadecimal characters.")
        return value
    }

    public fun isDeviceSecret(value: String?): Boolean =
        value != null && SECRET.matches(value) && value.toSet().size >= 8

    public fun isDeviceId(value: String?): Boolean = value != null && DEVICE_ID.matches(value)

    /**
     * A custom event: name `[A-Za-z0-9_.:-]{1,64}` not starting with `pushee_`; at most 20 flat
     * properties (string up to 256 characters, finite number, boolean, null); value within
     * +-1,000,000,000. Returns the wire form (empty properties and a null value are omitted).
     */
    public fun customEvent(name: String, properties: Map<String, Any?>?, value: Double?, notification: String?): Map<String, Any?> {
        if (!KEY.matches(name)) throw invalidEvent("Event names are 1 to 64 characters from A-Z, a-z, 0-9, _ . : -")
        if (name.lowercase().startsWith("pushee_")) throw invalidEvent("Event names starting with pushee_ are reserved.")
        val props = LinkedHashMap<String, Any?>()
        if (properties != null) {
            if (properties.size > MAX_EVENT_PROPERTIES) throw invalidEvent("At most $MAX_EVENT_PROPERTIES properties per event.")
            for ((key, v) in properties) {
                if (!KEY.matches(key)) throw invalidEvent("Property keys are 1 to 64 characters from A-Z, a-z, 0-9, _ . : -")
                props[key] = when (v) {
                    null, is Boolean -> v
                    is Number -> finiteNumber(v) ?: throw invalidEvent("Property values must be finite numbers.")
                    is String -> {
                        if (v.length > EVENT_PROPERTY_VALUE_MAX_LENGTH) throw invalidEvent("Property values are at most $EVENT_PROPERTY_VALUE_MAX_LENGTH characters.")
                        v
                    }
                    else -> throw invalidEvent("Property values are strings, numbers, booleans or null (no nested objects or lists).")
                }
            }
        }
        if (value != null && (!value.isFinite() || kotlin.math.abs(value) > MAX_EVENT_VALUE)) {
            throw invalidEvent("The event value must be a finite number between -1000000000 and 1000000000.")
        }
        val event = LinkedHashMap<String, Any?>()
        event["name"] = name
        if (props.isNotEmpty()) event["properties"] = props
        if (value != null) event["value"] = value
        if (notification != null) event["notification"] = notification
        return event
    }

    /** Arguments of `trackNotificationEvent`. */
    public fun notificationEvent(notificationId: String, action: String?) {
        if (notificationId.isEmpty() || notificationId.length > 64) throw invalidArgument("notificationId must be 1 to 64 characters.")
        if (action != null && (action.isEmpty() || action.length > 64)) throw invalidArgument("action must be 1 to 64 characters.")
    }

    private fun finiteNumber(n: Number): Number? = when (n) {
        is Double -> n.takeIf { it.isFinite() }
        is Float -> n.takeIf { it.isFinite() }
        else -> n
    }

    private fun invalidTags(message: String) = PusheeException(PusheeErrorCode.INVALID_TAGS, message)
    private fun invalidEvent(message: String) = PusheeException(PusheeErrorCode.INVALID_EVENT, message)
    internal fun invalidArgument(message: String) = PusheeException(PusheeErrorCode.INVALID_ARGUMENT, message)
}
