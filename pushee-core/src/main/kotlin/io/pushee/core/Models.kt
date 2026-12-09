package io.pushee.core

/** The SDK's version, sent as `sdk_version`. Kept equal to `VERSION_NAME` (checked by a test). */
public object PusheeSdk {
    public const val VERSION: String = "1.2.1"
}

/** What the device tells the server about itself at every registration. */
public class DeviceInfo(
    /** Android application id (`applicationId`) of the running app. */
    public val appIdentifier: String,
    /** IANA id, `null` if unknown. */
    public val timezone: String?,
    /** BCP-47 style tag, `null` if unknown. */
    public val language: String?,
    /** ISO 3166-1 alpha-2, `null` if unknown. */
    public val country: String?,
    /** The app's `versionName`, `null` if unknown. */
    public val appVersion: String? = null,
    /** `Build.VERSION.RELEASE`, `null` if unknown. */
    public val osVersion: String? = null,
    /** `Build.MODEL`, `null` if unknown. */
    public val deviceModel: String? = null,
)

public enum class PusheeEventType(public val wireName: String) {
    RECEIVED("received"),
    OPENED("opened"),
    CLICKED("clicked"),
    ;

    public companion object {
        public fun fromWire(value: String): PusheeEventType? = entries.firstOrNull { it.wireName == value }
    }
}

/** Event types of `POST /api/v1/sdk/devices/{id}/in-app-messages/{message}/events`. */
public enum class PusheeInAppEventType(public val wireName: String) {
    IMPRESSION("impression"),
    CLICK("click"),
    DISMISS("dismiss"),
    ;

    public companion object {
        public fun fromWire(value: String): PusheeInAppEventType? = entries.firstOrNull { it.wireName == value }
    }
}

/** The answer of the identity call. */
public data class IdentityResult(
    val subscriberId: String,
    val externalId: String?,
    val identityVerified: Boolean,
)

/** The registration answer's `identity`. */
public data class IdentityState(val required: Boolean, val verified: Boolean)

public data class PusheeAction(val id: String, val title: String)

/** A Pushee push, normalised from the FCM `data` map (contract, "Android (FCM HTTP v1)"). */
public data class PusheeNotification(
    /** The Pushee notification id (`pushee_id`); `null` for pushes not sent by Pushee. */
    val notificationId: String?,
    val title: String?,
    val body: String?,
    val imageUrl: String?,
    /** The customer's `data` keys, as strings. */
    val data: Map<String, String>,
    val actions: List<PusheeAction>,
    /**
     * The push's launch URL (`pushee_url`), as sent; `null` when there is none. The SDK opens it on
     * a tap of the notification body when it is safe ([LaunchUrl.safe]) and
     * `PusheeOptions.openLaunchUrl` is on. It also stays in [data] under `pushee_url`.
     */
    val launchUrl: String? = null,
    /** True for a silent (data-only) push (`pushee_silent: "true"`): nothing was shown. */
    val silent: Boolean = false,
)

/** A tap on a push or on one of its action buttons. */
public data class PusheeNotificationOpened(
    val notification: PusheeNotification,
    /** The id of the tapped action button, `null` when the notification itself was tapped. */
    val actionId: String?,
)

/** Remove a listener added with `addNotificationReceivedListener` / `addNotificationOpenedListener`. */
public fun interface PusheeSubscription {
    public fun remove()
}

public object Registration {
    /** The documented request fields of `POST /api/v1/sdk/devices`; nothing else is sent. */
    public val FIELDS: Set<String> = setOf(
        "device_secret", "platform", "app_identifier", "token", "device_id", "sdk_version",
        "apns_environment", "notifications_enabled", "timezone", "language", "country",
        "app_version", "os_version", "device_model",
    )

    /** Body of `POST /api/v1/sdk/devices` for Android. Unknown optional values are omitted, never null. */
    public fun body(
        credentials: DeviceCredentials,
        device: DeviceInfo,
        appIdentifier: String,
        token: String,
        notificationsEnabled: Boolean,
    ): Map<String, Any?> {
        val body = LinkedHashMap<String, Any?>()
        body["device_secret"] = credentials.deviceSecret
        body["platform"] = "android"
        body["app_identifier"] = appIdentifier
        body["token"] = token.trim()
        body["device_id"] = credentials.deviceId
        body["sdk_version"] = PusheeSdk.VERSION
        body["notifications_enabled"] = notificationsEnabled
        device.timezone?.takeIf { it.isNotEmpty() }?.let { body["timezone"] = it }
        device.language?.takeIf { it.isNotEmpty() }?.let { body["language"] = it }
        device.country?.takeIf { it.isNotEmpty() }?.let { body["country"] = it }
        device.appVersion?.takeIf { it.isNotEmpty() }?.let { body["app_version"] = it.take(32) }
        device.osVersion?.takeIf { it.isNotEmpty() }?.let { body["os_version"] = it.take(32) }
        device.deviceModel?.takeIf { it.isNotEmpty() }?.let { body["device_model"] = it.take(64) }
        return body
    }

    /** `{id, identity}`; `null` when the answer has no subscriber id. */
    public fun parseResponse(body: Any?): Pair<String, IdentityState>? {
        val map = body as? Map<*, *> ?: return null
        val id = map["id"] as? String
        if (id.isNullOrEmpty()) return null
        val identity = map["identity"] as? Map<*, *>
        return id to IdentityState(required = identity?.get("required") == true, verified = identity?.get("verified") == true)
    }
}

public object Payload {
    /**
     * Android FCM `data` map: all values are strings; keys starting with `pushee` are Pushee's
     * (`pushee_id`, `pushee_image`, `pushee_actions` as a JSON string, `pushee_url`,
     * `pushee_silent`, ...); every other key is the customer's. `pushee_url` is kept in [PusheeNotification.data]
     * as well. Intent extras of a background tap also carry FCM's own `google.*` / `gcm.*` keys;
     * they are dropped.
     */
    public fun parse(data: Map<String, String?>, title: String? = null, body: String? = null): PusheeNotification {
        val customer = LinkedHashMap<String, String>()
        for ((key, value) in data) {
            if (value == null) continue
            if (key == KEY_URL) {
                customer[key] = value
                continue
            }
            if (key.startsWith("pushee") || key.startsWith("google.") || key.startsWith("gcm.") || key == "from" || key == "collapse_key") continue
            customer[key] = value
        }
        return PusheeNotification(
            notificationId = data["pushee_id"]?.takeIf { it.isNotEmpty() },
            title = title?.takeIf { it.isNotEmpty() },
            body = body?.takeIf { it.isNotEmpty() },
            imageUrl = data["pushee_image"]?.takeIf { it.isNotEmpty() },
            data = customer,
            actions = actions(data["pushee_actions"]),
            launchUrl = data[KEY_URL]?.trim()?.takeIf { it.isNotEmpty() },
            silent = isSilent(data),
        )
    }

    /** A silent push: data only, `pushee_silent: "true"`. The SDK shows nothing for it. */
    public fun isSilent(data: Map<String, String?>): Boolean = data[KEY_SILENT]?.trim()?.equals("true", ignoreCase = true) == true

    public const val KEY_URL: String = "pushee_url"
    public const val KEY_SILENT: String = "pushee_silent"
    public const val KEY_LARGE_ICON: String = "pushee_large_icon"
    public const val KEY_GROUP: String = "pushee_group"
    public const val KEY_GROUP_SUMMARY: String = "pushee_group_summary"

    /** `pushee_actions` is a JSON string holding a list of `{id, title}`; malformed entries are skipped. */
    public fun actions(json: String?): List<PusheeAction> {
        val list = Json.parseOrNull(json) as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val id = map["id"] as? String
            val title = map["title"] as? String
            if (id.isNullOrEmpty() || title.isNullOrEmpty()) null else PusheeAction(id, title)
        }
    }
}

/**
 * Called for a push that arrived while the app was running (foreground on Android), and for every
 * silent push ([PusheeNotification.silent]), which FCM hands to the app also in the background.
 */
public fun interface NotificationReceivedListener {
    public fun onNotificationReceived(notification: PusheeNotification)
}

/** Called when the user tapped a push or one of its action buttons, also for the tap that launched the app. */
public fun interface NotificationOpenedListener {
    public fun onNotificationOpened(event: PusheeNotificationOpened)
}
