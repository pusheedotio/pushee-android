package io.pushee.core

/**
 * What the engine needs from the operating system. The Android library implements it with
 * Firebase Cloud Messaging and NotificationManagerCompat; tests use a fake.
 */
public interface PusheePlatform {
    public fun deviceInfo(): DeviceInfo

    /**
     * Whether notifications can be shown (contract rule 13): on Android 13+ `POST_NOTIFICATIONS`
     * granted, and on every version `NotificationManagerCompat.areNotificationsEnabled()`.
     */
    public fun notificationsPermitted(): Boolean

    /** Asks for the FCM registration token; calls back with `null` when it is unavailable. Any thread. */
    public fun fetchPushToken(callback: (String?) -> Unit)

    /** `FirebaseMessaging.deleteToken()` (401 recovery). Calls back when done, also on failure. Any thread. */
    public fun deletePushToken(callback: () -> Unit)
}

/** Fetches a fresh identity hash for an external id from YOUR backend (never compute it in the app). */
public fun interface IdentityHashProvider {
    /**
     * Runs on the SDK's background thread and may block (a network call to your backend). Return
     * `null` when no hash is available.
     */
    public fun identityHash(externalId: String): String?
}

/**
 * Extension point for features that ride on the device's identity (in-app messages plug in here
 * once the server ships them; the inbox is built into the engine). Callbacks run on the SDK's background thread.
 */
@InternalPusheeApi
public interface PusheeExtension {
    /** The device is registered (every launch, and when the subscriber id changed). */
    public fun onRegistered(context: PusheeExtensionContext, subscriberId: String) {}

    /** A push arrived while the app was running. Return `true` when the extension consumed it (it is then not shown). */
    public fun onPushReceived(context: PusheeExtensionContext, data: Map<String, String>): Boolean = false

    /** The app came to the foreground. */
    public fun onForeground(context: PusheeExtensionContext) {}
}

/** What an extension may do: authenticated device calls under `/api/v1/sdk/devices/{id}/...`. */
@InternalPusheeApi
public interface PusheeExtensionContext {
    public val subscriberId: String?

    /**
     * Sends `method /api/v1/sdk/devices/{id}/{pathSuffix}` with the app key and the device secret.
     * Runs on the SDK thread (blocking); no retry, no queue: the extension decides.
     */
    public fun deviceRequest(method: String, pathSuffix: String, body: Any?): ApiOutcome
}
