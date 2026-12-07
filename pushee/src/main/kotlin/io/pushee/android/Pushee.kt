package io.pushee.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.OnNewIntentProvider
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.LifecycleOwner
import io.pushee.core.EngineConfig
import io.pushee.core.IdentityResult
import io.pushee.core.InboxUnreadCountListener
import io.pushee.core.InternalPusheeApi
import io.pushee.core.LaunchUrl
import io.pushee.core.NotificationOpenedListener
import io.pushee.core.NotificationReceivedListener
import io.pushee.core.Payload
import io.pushee.core.PusheeEngine
import io.pushee.core.PusheeErrorCode
import io.pushee.core.PusheeEventType
import io.pushee.core.PusheeException
import io.pushee.core.PusheeExtension
import io.pushee.core.PusheeInAppMessages
import io.pushee.core.PusheeInbox
import io.pushee.core.PusheeInboxMessage
import io.pushee.core.PusheeInboxPage
import io.pushee.core.PusheeLogLevel
import io.pushee.core.PusheeLogger
import io.pushee.core.PusheeNotificationOpened
import io.pushee.core.PusheeSdk
import io.pushee.core.PusheeSubscription
import io.pushee.core.PusheeTask
import io.pushee.core.ThreadScheduler
import io.pushee.core.UrlConnectionTransport

/**
 * The Pushee SDK for native Android apps. Call [init] once in `Application.onCreate()`, so a tap
 * that launched the app is reported and FCM token callbacks find the SDK running.
 *
 * Calls that talk to the server return a [PusheeTask]: `await()` it from a coroutine, add
 * `onComplete { }` (main thread), or ignore it; the call still runs, waits in the queue while
 * offline and is retried following the contract's rules.
 */
public object Pushee {
    private const val TAG = "Pushee"
    private const val MAX_PENDING = 20

    /** Marks an intent the SDK already reported, so it is never reported twice. */
    internal const val EXTRA_CONSUMED = "io.pushee.consumed"

    private val lock = Any()

    @Volatile
    private var engine: PusheeEngine? = null

    @Volatile
    private var inApp: PusheeInAppMessages? = null
    // Holds the application context only; activities are weak references.
    @SuppressLint("StaticFieldLeak")
    private var inAppRenderer: InAppRenderer? = null
    private var options: PusheeOptions? = null
    private var appContext: Context? = null
    private val pendingOpened = ArrayList<PusheeNotificationOpened>()
    private val pendingExtensions = ArrayList<PusheeExtension>()
    private val permissionTasks = ArrayList<PusheeTask<Boolean>>()

    /** The SDK version, sent as `sdk_version`. */
    @JvmStatic
    public val version: String get() = PusheeSdk.VERSION

    @JvmStatic
    public val isInitialized: Boolean get() = engine != null

    /**
     * Starts the SDK: loads (or creates) the device secret, registers the device with the current
     * FCM token on every launch (contract rule 7), and replays calls queued by an earlier run.
     */
    @JvmStatic
    public fun init(context: Context, options: PusheeOptions) {
        require(options.appKey.isNotBlank()) { "Pushee.init needs the project's public app key (pk_...)." }
        val app = context.applicationContext
        val logger = PusheeLogger(options.logLevel) { level, message -> Log.println(priority(level), TAG, message) }
        val created: PusheeEngine
        val opened: List<PusheeNotificationOpened>
        val extensions: List<PusheeExtension>
        synchronized(lock) {
            if (engine != null) {
                logger.warn("init() was called more than once; the first configuration stays in effect.")
                return
            }
            if (!options.appKey.trim().startsWith("pk_")) {
                logger.warn("The app key does not start with pk_. Use the project's public app key, never a REST key.")
            }
            val store = KeystoreStore(app)
            val scheduler = ThreadScheduler(logger)
            created = PusheeEngine(
                EngineConfig(
                    appKey = options.appKey.trim(),
                    appIdentifier = options.appIdentifier,
                    consentRequired = options.consentRequired,
                    identityHashProvider = options.identityHashProvider,
                ),
                AndroidPlatform(app, logger),
                store,
                UrlConnectionTransport(),
                scheduler,
                ContextCompat.getMainExecutor(app),
                logger,
            )
            // Created before start(): it hooks into registration to fetch on the first launch.
            val renderer = InAppRenderer(app, logger)
            inAppRenderer = renderer
            inApp = PusheeInAppMessages(created, store, scheduler, renderer, ContextCompat.getMainExecutor(app), logger)
            this.options = options
            this.appContext = app
            engine = created
            opened = ArrayList(pendingOpened).also { pendingOpened.clear() }
            extensions = ArrayList(pendingExtensions).also { pendingExtensions.clear() }
        }
        extensions.forEach { created.addExtension(it) }
        NotificationRenderer.ensureDefaultChannel(app)
        (app as? Application)?.registerActivityLifecycleCallbacks(Lifecycle)
        // Started from an activity that is already in the foreground (a cross-platform bridge that
        // starts the SDK late): its start and resume were missed, so adopt them (on the main thread).
        (context as? Activity)?.let { activity -> Handler(Looper.getMainLooper()).post { Lifecycle.adopt(activity) } }
        watchNetwork(app, created)
        created.start()
        opened.forEach { created.handleOpened(it) }
    }

    /**
     * Asks for notification permission (Android 13+ `POST_NOTIFICATIONS`; earlier versions have
     * none to ask for) and registers again when the answer changed `notifications_enabled`.
     * Completes with whether notifications can be shown.
     */
    @JvmStatic
    public fun requestPermission(activity: Activity): PusheeTask<Boolean> {
        val current = engine ?: return notInitialized()
        val task = PusheeTask<Boolean>(ContextCompat.getMainExecutor(activity))
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            current.refreshPermission()
            task.succeed(current.notificationsPermitted())
            return task
        }
        synchronized(lock) { permissionTasks.add(task) }
        activity.startActivity(Intent(activity, PusheePermissionActivity::class.java))
        return task
    }

    /** Whether notifications can be shown right now (permission and the app's system setting). */
    @JvmStatic
    public fun notificationsPermitted(): Boolean = engine?.notificationsPermitted() ?: false

    /**
     * Sets the external id (your user id). Pass [identityHash] (HMAC-SHA256 of the external id with
     * the project's identity secret, computed by YOUR server) when the project uses identity
     * verification.
     */
    @JvmStatic
    @JvmOverloads
    public fun login(externalId: String, identityHash: String? = null): PusheeTask<IdentityResult> =
        engine?.login(externalId, identityHash) ?: notInitialized()

    /** Clears the external id and removes [removeTags]. The device stays registered. */
    @JvmStatic
    @JvmOverloads
    public fun logout(removeTags: List<String> = emptyList()): PusheeTask<IdentityResult> =
        engine?.logout(removeTags) ?: notInitialized()

    /** Merges tags: strings, numbers, booleans; `null` removes a key. Completes with the device's tags. */
    @JvmStatic
    public fun setTags(tags: Map<String, Any?>): PusheeTask<Map<String, String>> = engine?.setTags(tags) ?: notInitialized()

    @JvmStatic
    public fun removeTags(keys: List<String>): PusheeTask<Map<String, String>> = engine?.removeTags(keys) ?: notInitialized()

    /**
     * Tracks a custom event, e.g. `trackEvent("purchase", mapOf("sku" to "A-1"), 9.99)`. Validated
     * at once (an invalid event fails and is never queued), batched, kept until the device is
     * registered, and attributed to a Pushee notification opened in the last 24 hours.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackEvent(name: String, properties: Map<String, Any?>? = null, value: Double? = null): PusheeTask<Unit> =
        engine?.trackEvent(name, properties, value) ?: notInitialized()

    /** Reports `received` / `opened` / `clicked` for a Pushee notification id (the SDK already reports received and clicked). */
    @JvmStatic
    @JvmOverloads
    public fun trackNotificationEvent(notificationId: String, type: PusheeEventType, action: String? = null): PusheeTask<Unit> =
        engine?.trackNotificationEvent(notificationId, type, action) ?: notInitialized()

    /** Records the user's privacy consent (only with `consentRequired`). Persisted. */
    @JvmStatic
    public fun setConsentGiven(given: Boolean) {
        engine?.setConsentGiven(given) ?: Log.w(TAG, "setConsentGiven before init() has no effect.")
    }

    /** In-app opt-out: `false` stops pushes to this device (`notifications_enabled: false`) without touching the permission. */
    @JvmStatic
    public fun setPushEnabled(enabled: Boolean) {
        engine?.setPushEnabled(enabled) ?: Log.w(TAG, "setPushEnabled before init() has no effect.")
    }

    /** The value last passed to [setPushEnabled] (true if never set). */
    @JvmStatic
    public val pushEnabled: Boolean get() = engine?.pushEnabled ?: true

    /** The subscriber id once the device is registered, else `null`. Safe to send to YOUR backend. */
    @JvmStatic
    public val subscriberId: String? get() = engine?.subscriberId

    /** Pushes that arrive while the app is running. Missed ones (before the first listener) are replayed, up to 20. */
    @JvmStatic
    public fun addNotificationReceivedListener(listener: NotificationReceivedListener): PusheeSubscription =
        engine?.addNotificationReceivedListener(listener) ?: throw notInitializedError()

    /** Taps on a push or one of its buttons, including the tap that launched the app. Runs on the main thread. */
    @JvmStatic
    public fun addNotificationOpenedListener(listener: NotificationOpenedListener): PusheeSubscription =
        engine?.addNotificationOpenedListener(listener) ?: throw notInitializedError()

    /**
     * Reports the tap on a notification FCM showed in the background, carried by an activity's
     * intent. The SDK does this itself for activities created after [init] and for
     * `ComponentActivity.onNewIntent`; call it from `onNewIntent` of other activities.
     * Returns true when the intent came from a Pushee notification. Each intent is reported once.
     * A launch URL in the push is opened (unless `PusheeOptions.openLaunchUrl` is false).
     */
    @JvmStatic
    public fun handleIntent(intent: Intent?): Boolean {
        val extras = intent?.extras ?: return false
        if (extras.getBoolean(EXTRA_CONSUMED, false) || extras.getString("pushee_id") == null) return false
        intent.putExtra(EXTRA_CONSUMED, true)
        val event = PusheeNotificationOpened(Payload.parse(bundleStrings(extras)), null)
        notificationOpened(event)
        appContext?.let { openLaunchUrl(it, event) }
        return true
    }

    /**
     * In-app messages: modals, banners, full-screen takeovers and cards from the dashboard, shown
     * on the resumed activity. Local triggers, app events, pause/resume and a click listener; see
     * [PusheeInAppMessages]. Throws `not_initialized` before [init].
     */
    @JvmStatic
    public val inAppMessages: PusheeInAppMessages
        get() = inApp ?: throw notInitializedError()

    /**
     * The Message Center (inbox): `Pushee.inbox.list()`, `unreadCount()`, `markRead(id)`,
     * `markUnread(id)`, `markAllRead()`, `delete(id)` and the observable unread count
     * (`addUnreadCountListener`). `PusheeInboxView` is a drop-in screen on top of it.
     */
    @JvmStatic
    public val inbox: PusheeInbox get() = InboxFacade

    /** Resolves when the queue has nothing left to do right now. */
    @JvmStatic
    public fun flush(): PusheeTask<Unit> = engine?.flush() ?: notInitialized()

    /** For the SDK's own feature modules (in-app messages, inbox). */
    @InternalPusheeApi
    @JvmStatic
    public fun addExtension(extension: PusheeExtension) {
        val current = synchronized(lock) { engine ?: run { pendingExtensions.add(extension); null } }
        current?.addExtension(extension)
    }

    // ---- called by the SDK's components ----

    internal fun onNewToken(token: String) {
        engine?.onPushToken(token)
    }

    /** A Pushee push reached `onMessageReceived` (foreground). Runs on FCM's worker thread. */
    internal fun onPushMessage(context: Context, data: Map<String, String>, title: String?, body: String?, channelId: String?, collapseKey: String?) {
        val notification = Payload.parse(data, title, body)
        val current = engine
        if (current != null && current.extensionConsumesPush(data)) return
        // A silent push shows nothing; the received listeners get it with `silent = true`.
        val show = !notification.silent && try {
            options?.foregroundNotificationFilter?.shouldShow(notification) ?: true
        } catch (e: Exception) {
            true
        }
        if (show) NotificationRenderer.show(context.applicationContext, notification, data, channelId, collapseKey)
        current?.handleReceived(notification)
    }

    internal fun notificationOpened(event: PusheeNotificationOpened) {
        val current = synchronized(lock) {
            engine ?: run {
                pendingOpened.add(event)
                while (pendingOpened.size > MAX_PENDING) pendingOpened.removeAt(0)
                null
            }
        }
        current?.handleOpened(event)
    }

    /**
     * Opens the push's launch URL for a tap on the notification body (`Intent.ACTION_VIEW`) when
     * [PusheeOptions.openLaunchUrl] is on and the URL is safe. Returns true when an activity started.
     */
    internal fun openLaunchUrl(context: Context, event: PusheeNotificationOpened): Boolean {
        val enabled = options?.openLaunchUrl ?: true
        val url = LaunchUrl.toOpen(event, enabled)
        if (url == null) {
            // The URL itself is never logged: it may carry personal data.
            if (enabled && event.actionId == null && event.notification.launchUrl != null) {
                Log.w(TAG, "The push's launch URL is not opened: it is invalid or uses a scheme that is never opened.")
            }
            return false
        }
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No app can open the push's launch URL.")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "The push's launch URL could not be opened.")
            false
        }
    }

    internal fun onPermissionResult() {
        val current = engine ?: return
        current.refreshPermission()
        val permitted = current.notificationsPermitted()
        val tasks = synchronized(lock) { ArrayList(permissionTasks).also { permissionTasks.clear() } }
        tasks.forEach { it.succeed(permitted) }
    }

    internal fun bundleStrings(bundle: Bundle): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in bundle.keySet()) {
            @Suppress("DEPRECATION")
            val value = bundle.get(key) as? String ?: continue
            out[key] = value
        }
        return out
    }

    private fun watchNetwork(context: Context, engine: PusheeEngine) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = engine.onNetworkAvailable()
            })
        } catch (e: Exception) {
            // ACCESS_NETWORK_STATE removed by the app: waiting calls retry on their own timer.
        }
    }

    /** [inbox] before and after [init]: calls before init fail with `not_initialized`. */
    private object InboxFacade : PusheeInbox {
        override fun list(limit: Int, cursor: String?, unreadOnly: Boolean): PusheeTask<PusheeInboxPage> =
            engine?.inbox?.list(limit, cursor, unreadOnly) ?: notInitialized()

        override fun unreadCount(): PusheeTask<Int> = engine?.inbox?.unreadCount() ?: notInitialized()

        override fun markRead(messageId: String): PusheeTask<PusheeInboxMessage> = engine?.inbox?.markRead(messageId) ?: notInitialized()

        override fun markUnread(messageId: String): PusheeTask<PusheeInboxMessage> = engine?.inbox?.markUnread(messageId) ?: notInitialized()

        override fun markAllRead(): PusheeTask<Unit> = engine?.inbox?.markAllRead() ?: notInitialized()

        override fun delete(messageId: String): PusheeTask<Unit> = engine?.inbox?.delete(messageId) ?: notInitialized()

        override val currentUnreadCount: Int? get() = engine?.inbox?.currentUnreadCount

        override fun addUnreadCountListener(listener: InboxUnreadCountListener): PusheeSubscription =
            engine?.inbox?.addUnreadCountListener(listener) ?: run {
                Log.w(TAG, "Pushee.inbox.addUnreadCountListener before init() has no effect.")
                PusheeSubscription { }
            }

        override fun refreshUnreadCount() {
            engine?.inbox?.refreshUnreadCount()
        }
    }

    private object Lifecycle : Application.ActivityLifecycleCallbacks {
        private var started = 0

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            // A recreated activity (rotation, process restore) carries the original intent again.
            if (savedInstanceState == null) handleIntent(activity.intent)
            (activity as? OnNewIntentProvider)?.addOnNewIntentListener { intent -> handleIntent(intent) }
        }

        /** An activity that was started (and maybe resumed) before [init]: counted as if the callbacks had come. */
        fun adopt(activity: Activity) {
            val state = (activity as? LifecycleOwner)?.lifecycle?.currentState ?: return
            if (!state.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
            if (started == 0) {
                started = 1
                engine?.onForeground()
                inApp?.onForeground()
            }
            if (state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) inAppRenderer?.onResumed(activity)
        }

        // Started activities are counted: the app is in the foreground while one is started. The
        // in-app session rules (new session after 30 minutes in the background) are in the core.
        override fun onActivityStarted(activity: Activity) {
            if (started++ == 0) {
                engine?.onForeground()
                inApp?.onForeground()
            }
        }

        override fun onActivityStopped(activity: Activity) {
            started = (started - 1).coerceAtLeast(0)
            // A rotation stops and starts again at once: a moment in the background, the same session.
            if (started == 0) inApp?.onBackground()
        }

        override fun onActivityResumed(activity: Activity) {
            inAppRenderer?.onResumed(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            inAppRenderer?.onPaused(activity)
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

        override fun onActivityDestroyed(activity: Activity) {
            inAppRenderer?.onDestroyed(activity)
        }
    }

    private fun priority(level: PusheeLogLevel): Int = when (level) {
        PusheeLogLevel.DEBUG -> Log.DEBUG
        PusheeLogLevel.INFO -> Log.INFO
        PusheeLogLevel.WARN -> Log.WARN
        else -> Log.ERROR
    }

    private fun notInitializedError() = PusheeException(PusheeErrorCode.NOT_INITIALIZED, "Call Pushee.init(context, PusheeOptions(appKey)) first.")

    private fun <T> notInitialized(): PusheeTask<T> = PusheeTask.failed(notInitializedError())
}
