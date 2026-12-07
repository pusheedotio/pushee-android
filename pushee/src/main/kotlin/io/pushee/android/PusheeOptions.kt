package io.pushee.android

import io.pushee.core.IdentityHashProvider
import io.pushee.core.PusheeLogLevel
import io.pushee.core.PusheeNotification

/** Decides whether a push that arrived in the foreground is shown as a notification. */
public fun interface ForegroundNotificationFilter {
    public fun shouldShow(notification: PusheeNotification): Boolean
}

/**
 * Settings for [Pushee.init]. Kotlin: `PusheeOptions(appKey = "pk_...")`.
 * Java: `new PusheeOptions.Builder("pk_...").build()`.
 */
public data class PusheeOptions(
    /** The project's public app key (`pk_...`). Public by design: it ships in every build. */
    val appKey: String,
    /** Overrides the application id sent as `app_identifier`. Defaults to the running app's. */
    val appIdentifier: String? = null,
    /**
     * Privacy consent (for example GDPR): when true the SDK sends nothing, and stores nothing it
     * would send, until [Pushee.setConsentGiven] (now or on an earlier launch).
     */
    val consentRequired: Boolean = false,
    /**
     * Fetches a fresh identity hash for the signed-in user from YOUR backend. Called (on the SDK's
     * background thread) when registration answers `identity.verified: false`, and once after the
     * server rejected a stored hash (identity secret rotated).
     */
    val identityHashProvider: IdentityHashProvider? = null,
    /** Default [PusheeLogLevel.WARN]. Secrets, tokens and the app key are never logged at any level. */
    val logLevel: PusheeLogLevel = PusheeLogLevel.WARN,
    /** Whether pushes that arrive while the app is in the foreground are shown. Default true. */
    val foregroundNotificationFilter: ForegroundNotificationFilter = ForegroundNotificationFilter { true },
    /**
     * Whether a tap on the notification body opens the push's launch URL (`pushee_url`) with
     * `Intent.ACTION_VIEW` instead of the launcher activity: http(s) in the browser or your App
     * Links, any other scheme as a deep link. Unsafe URLs (`javascript:`, `data:`, `file:`, ...)
     * are never opened. Action buttons never open it. The tap is reported and the opened listeners
     * get [io.pushee.core.PusheeNotification.launchUrl] either way. Default true.
     */
    val openLaunchUrl: Boolean = true,
) {
    public class Builder(private val appKey: String) {
        private var appIdentifier: String? = null
        private var consentRequired = false
        private var identityHashProvider: IdentityHashProvider? = null
        private var logLevel = PusheeLogLevel.WARN
        private var filter = ForegroundNotificationFilter { true }
        private var openLaunchUrl = true

        public fun appIdentifier(value: String?): Builder = apply { appIdentifier = value }
        public fun consentRequired(value: Boolean): Builder = apply { consentRequired = value }
        public fun identityHashProvider(value: IdentityHashProvider?): Builder = apply { identityHashProvider = value }
        public fun logLevel(value: PusheeLogLevel): Builder = apply { logLevel = value }
        public fun foregroundNotificationFilter(value: ForegroundNotificationFilter): Builder = apply { filter = value }
        public fun openLaunchUrl(value: Boolean): Builder = apply { openLaunchUrl = value }

        public fun build(): PusheeOptions =
            PusheeOptions(appKey, appIdentifier, consentRequired, identityHashProvider, logLevel, filter, openLaunchUrl)
    }
}
