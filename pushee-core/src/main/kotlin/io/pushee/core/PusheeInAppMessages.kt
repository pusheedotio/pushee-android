package io.pushee.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/** What the shown message reports back. Safe to call from any thread, more than once. */
@InternalPusheeApi
public interface InAppInteraction {
    public fun buttonTapped(button: InAppButton)

    /** The close button, a tap outside a modal or card, a swipe on a banner, `dismiss_after_seconds`. */
    public fun dismissed()
}

/** The UI and the app-facing side effects of in-app messages. The Android library draws Views; tests use a fake. */
@InternalPusheeApi
public interface InAppPlatform {
    /**
     * Shows [message] (on the main thread; this is called on the SDK thread). Calls [shown] once:
     * `true` when it is on screen, `false` when it cannot be shown now (no resumed activity); it is
     * then not counted. Taps and dismissals come back through [interaction].
     */
    public fun present(message: InAppMessage, interaction: InAppInteraction, shown: (Boolean) -> Unit)

    /** Removes the message on screen, if any. */
    public fun dismiss()

    /** `open_url` and `deep_link`: hand the URL to the system (`Intent.ACTION_VIEW` on Android). */
    public fun openUrl(url: String)

    /** `request_push_permission`: like `Pushee.requestPermission`. */
    public fun requestPushPermission()

    /** The device's current language tag (`de-AT`), sent as `language`. */
    public fun language(): String?
}

/**
 * In-app messages: modals, banners, full-screen takeovers and cards shown inside the running app.
 * Reach it as `Pushee.inAppMessages`.
 *
 * ```kotlin
 * Pushee.inAppMessages.addTrigger("level", 7)
 * Pushee.inAppMessages.triggerEvent("checkout_done")
 * Pushee.inAppMessages.onClick { click -> Log.d("app", "${click.messageId} ${click.buttonId}") }
 * ```
 *
 * Messages are fetched when a session starts (the app comes to the foreground for the first time,
 * or again after 30 minutes in the background) and shown when their triggers hold. See
 * docs/in-app-messages.md. Sessions, fetching, evaluation and showing run on the SDK thread (the
 * engine's [PusheeScheduler], also the clock); public methods may be called from any thread.
 * Without privacy consent (`consentRequired`) nothing is fetched, shown, stored or reported.
 */
public class PusheeInAppMessages @InternalPusheeApi constructor(
    private val engine: PusheeEngine,
    store: SecureStore,
    private val scheduler: PusheeScheduler,
    private val platform: InAppPlatform,
    private val callbackExecutor: Executor,
    private val log: PusheeLogger,
) {
    private val storage = InAppStorage(store)

    // ---- state, confined to the scheduler thread ----
    private var loaded = false
    private var messages: List<InAppMessage> = emptyList()
    private var session = 0
    private var sessionStartedAt: Long? = null
    private var foreground = false
    private var backgroundedAt: Long? = null
    private var lastFetchAt: Long? = null

    /** The session start found no subscriber (or no consent): fetch and evaluate once registered. */
    private var fetchWaitsForRegistration = false

    /** The id of the message on screen (or being put on screen). */
    private var displayedMessageId: String? = null
    private val timers = ArrayList<Cancellable>()

    // ---- trigger state and the pause switch: any thread, changed in call order ----
    private val triggerLock = Any()
    private val triggerState = LinkedHashMap<String, Any>()

    @Volatile
    private var paused = false
    private val clickListeners = CopyOnWriteArrayList<PusheeInAppClickListener>()

    init {
        engine.addExtension(object : PusheeExtension {
            override fun onRegistered(context: PusheeExtensionContext, subscriberId: String) {
                // Posted: a fetch inside the registration call would run in the middle of the queue's loop.
                scheduler.execute { deviceRegistered() }
            }
        })
    }

    // ------------------------------------------------------------------------------------------
    // Triggers (any thread)
    // ------------------------------------------------------------------------------------------

    /**
     * Sets a trigger (memory only, cleared when the app process ends) and evaluates the messages.
     * Keys are 1 to 64 characters of `A-Z a-z 0-9 _ . : -`; [value] is a String (at most 256
     * characters), a number or a Boolean. Invalid triggers are logged and ignored.
     */
    public fun addTrigger(key: String, value: Any) {
        addTriggers(mapOf(key to value))
    }

    /** Sets several triggers at once (one evaluation). */
    public fun addTriggers(triggers: Map<String, Any>) {
        val valid = LinkedHashMap<String, Any>()
        for ((key, raw) in triggers) {
            if (!isValidName(key)) {
                log.warn("In-app trigger key \"$key\" ignored: use 1 to 64 characters of A-Z a-z 0-9 _ . : -")
                continue
            }
            val value = InAppDecoder.tagValue(raw)
            if (value == null) {
                log.warn("In-app trigger \"$key\" ignored: values are a String, a finite number or a Boolean.")
                continue
            }
            if (value is String && value.length > MAX_TRIGGER_VALUE_LENGTH) {
                log.warn("In-app trigger \"$key\" ignored: string values are at most $MAX_TRIGGER_VALUE_LENGTH characters.")
                continue
            }
            valid[key] = value
        }
        if (valid.isEmpty()) return
        synchronized(triggerLock) { triggerState.putAll(valid) }
        onEngine { evaluate(InAppMoment.None) }
    }

    public fun removeTrigger(key: String) {
        removeTriggers(listOf(key))
    }

    public fun removeTriggers(keys: List<String>) {
        synchronized(triggerLock) { keys.forEach { triggerState.remove(it) } }
        onEngine { evaluate(InAppMoment.None) }
    }

    public fun clearTriggers() {
        synchronized(triggerLock) { triggerState.clear() }
        onEngine { evaluate(InAppMoment.None) }
    }

    /** The current trigger state (a copy). */
    public val triggers: Map<String, Any> get() = synchronized(triggerLock) { LinkedHashMap(triggerState) }

    /**
     * Reports an app event for `event` triggers. Local only: nothing is sent to Pushee. Names are 1
     * to 64 characters of `A-Z a-z 0-9 _ . : -`, case sensitive.
     */
    public fun triggerEvent(name: String) {
        if (!isValidName(name)) {
            log.warn("In-app event \"$name\" ignored: use 1 to 64 characters of A-Z a-z 0-9 _ . : -")
            return
        }
        onEngine { evaluate(InAppMoment.Event(name)) }
    }

    // ------------------------------------------------------------------------------------------
    // Pause and click listener (any thread)
    // ------------------------------------------------------------------------------------------

    /** While paused nothing is shown (evaluations are skipped, not queued). A message already on screen stays. */
    public fun pause() {
        paused = true
    }

    /** Ends [pause] and evaluates the messages whose conditions hold now. */
    public fun resume() {
        paused = false
        onEngine { evaluate(InAppMoment.None) }
    }

    public val isPaused: Boolean get() = paused

    /**
     * Called on the main thread when a button of an in-app message is tapped, before the SDK
     * performs its action (open the URL, set the tag, ...).
     */
    public fun onClick(listener: PusheeInAppClickListener): PusheeSubscription {
        clickListeners.add(listener)
        return PusheeSubscription { clickListeners.remove(listener) }
    }

    // ------------------------------------------------------------------------------------------
    // App lifecycle (the Android library calls these; any thread)
    // ------------------------------------------------------------------------------------------

    /**
     * The app came to the foreground. The first time in the process starts a session; after at
     * least [SESSION_TIMEOUT_MS] in the background a new one starts, otherwise the session goes on.
     */
    @InternalPusheeApi
    public fun onForeground(): Unit = onEngine {
        if (foreground) return@onEngine
        foreground = true
        val since = backgroundedAt
        backgroundedAt = null
        when {
            sessionStartedAt == null -> startSession()
            since != null && scheduler.now() - since >= SESSION_TIMEOUT_MS -> startSession()
            else -> scheduleSessionTimers()
        }
    }

    /** The app went to the background: `session_time` timers stop. */
    @InternalPusheeApi
    public fun onBackground(): Unit = onEngine {
        if (!foreground) return@onEngine
        foreground = false
        backgroundedAt = scheduler.now()
        cancelTimers()
    }

    // ------------------------------------------------------------------------------------------
    // Sessions and fetching (SDK thread)
    // ------------------------------------------------------------------------------------------

    private fun startSession() {
        load()
        session += 1
        if (engine.inAppAllowed) storage.saveSession(session)
        sessionStartedAt = scheduler.now()
        cancelTimers()
        refreshMessages()
        evaluate(InAppMoment.SessionStart)
        scheduleSessionTimers()
    }

    /**
     * Registration succeeded. When this session's fetch had no subscriber (the first launch: the
     * FCM token arrives after the app came to the foreground; or consent was given later), fetch
     * now and evaluate the session start.
     */
    private fun deviceRegistered() {
        if (!fetchWaitsForRegistration || sessionStartedAt == null || !foreground) return
        fetchWaitsForRegistration = false
        lastFetchAt = null
        load()
        refreshMessages()
        evaluate(InAppMoment.SessionStart)
        scheduleSessionTimers()
    }

    /** Reads the cache and the session counter once (only with consent: before it nothing is stored). */
    private fun load() {
        if (loaded || !engine.inAppAllowed) return
        loaded = true
        if (sessionStartedAt == null) {
            session = storage.session()
        } else {
            // A session started before consent: number it after the stored ones.
            session = storage.session() + 1
            storage.saveSession(session)
        }
        messages = storage.cache()?.let { InAppDecoder.decodeList(Json.parseOrNull(it.body)) } ?: emptyList()
    }

    /** `200` replaces the cache, `304` keeps it; errors keep it too (messages show offline). */
    private fun refreshMessages() {
        if (!engine.inAppAllowed) {
            fetchWaitsForRegistration = true
            return
        }
        val subscriber = engine.subscriberId
        var cache = storage.cache()
        if (cache?.subscriberId != null && subscriber != null && cache.subscriberId != subscriber) {
            storage.saveCache(null)
            messages = emptyList()
            cache = null
        }
        if (subscriber == null) {
            fetchWaitsForRegistration = true
            return
        }
        val now = scheduler.now()
        lastFetchAt?.let { if (now - it < MIN_FETCH_INTERVAL_MS) return }
        lastFetchAt = now
        when (val fetch = engine.fetchInAppMessages(cache?.etag, platform.language())) {
            is InAppFetch.Modified -> {
                fetchWaitsForRegistration = false
                val list = InAppDecoder.decodeList(fetch.body)
                if (list == null) {
                    log.warn("In-app messages: unreadable list; keeping the cached one.")
                    return
                }
                storage.saveCache(InAppCache(fetch.subscriberId, fetch.etag, Json.encode(fetch.body)))
                messages = list
                log.debug("In-app messages: ${list.size} displayable.")
            }
            is InAppFetch.NotModified -> {
                fetchWaitsForRegistration = false
                log.debug("In-app messages: not modified.")
            }
            InAppFetch.NotRegistered -> fetchWaitsForRegistration = true
            InAppFetch.Failed -> log.info("In-app messages could not be fetched; using the cached list.")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Evaluation and showing (SDK thread)
    // ------------------------------------------------------------------------------------------

    /**
     * Picks the eligible message with the highest priority and shows it. Nothing happens while a
     * message is on screen, while paused or without consent (the evaluation is skipped, not queued).
     */
    private fun evaluate(moment: InAppMoment) {
        if (displayedMessageId != null || paused || !engine.inAppAllowed) return
        load()
        val context = InAppEvaluationContext(
            now = scheduler.now(),
            moment = moment,
            sessionStartedAt = sessionStartedAt,
            session = session,
            triggers = triggers,
            states = storage.states(),
        )
        val message = InAppEvaluator.select(messages, context) ?: return
        val id = message.id
        displayedMessageId = id
        val interaction = object : InAppInteraction {
            override fun buttonTapped(button: InAppButton) = onEngine { buttonTapped(id, button) }
            override fun dismissed() = onEngine { dismissed(id) }
        }
        try {
            platform.present(message, interaction) { shown -> onEngine { presented(id, shown) } }
        } catch (e: RuntimeException) {
            log.error("Showing an in-app message failed (${e::class.java.simpleName}).")
            displayedMessageId = null
        }
    }

    private fun presented(id: String, shown: Boolean) {
        if (!shown) {
            if (displayedMessageId == id) displayedMessageId = null
            log.debug("In-app message $id could not be shown now.")
            return
        }
        storage.recordImpression(id, scheduler.now(), session)
        engine.sendInAppEvent(id, PusheeInAppEventType.IMPRESSION, null)
    }

    /** Reports `click`, calls the click listeners, closes the message and performs the action (no extra `dismiss`). */
    private fun buttonTapped(messageId: String, button: InAppButton) {
        if (displayedMessageId != messageId) return
        displayedMessageId = null
        engine.sendInAppEvent(messageId, PusheeInAppEventType.CLICK, button.id)
        val click = PusheeInAppClick(messageId, button.id, button.action)
        // The callback executor is the main thread, like the platform's actions: listeners run first.
        for (listener in clickListeners) {
            callbackExecutor.execute {
                try {
                    listener.onClick(click)
                } catch (e: Throwable) {
                    log.error("An in-app click listener threw ${e::class.java.simpleName}.")
                }
            }
        }
        platform.dismiss()
        when (val action = button.action) {
            PusheeInAppAction.Dismiss -> Unit
            is PusheeInAppAction.OpenUrl -> platform.openUrl(action.url)
            is PusheeInAppAction.DeepLink -> platform.openUrl(action.url)
            PusheeInAppAction.RequestPushPermission -> platform.requestPushPermission()
            is PusheeInAppAction.SetTag -> engine.setTags(mapOf(action.key to action.value))
            is PusheeInAppAction.TrackEvent -> evaluate(InAppMoment.Event(action.name))
        }
    }

    private fun dismissed(messageId: String) {
        if (displayedMessageId != messageId) return
        displayedMessageId = null
        platform.dismiss()
        engine.sendInAppEvent(messageId, PusheeInAppEventType.DISMISS, null)
    }

    // ------------------------------------------------------------------------------------------
    // Session timers (SDK thread)
    // ------------------------------------------------------------------------------------------

    /** One timer per `session_time` threshold not reached yet in this session. */
    private fun scheduleSessionTimers() {
        cancelTimers()
        val started = sessionStartedAt ?: return
        if (!foreground) return
        val elapsed = scheduler.now() - started
        val thresholds = messages.flatMap { m -> m.triggers.filterIsInstance<InAppCondition.SessionTime>().map { it.seconds * 1000L } }.toSortedSet()
        val current = session
        for (at in thresholds) {
            if (at <= elapsed) continue
            timers.add(
                scheduler.schedule(at - elapsed) {
                    if (current == session && foreground) evaluate(InAppMoment.None)
                },
            )
        }
    }

    private fun cancelTimers() {
        timers.forEach { it.cancel() }
        timers.clear()
    }

    private fun onEngine(block: () -> Unit) {
        scheduler.execute(block)
    }

    public companion object {
        /** At most one fetch a minute. */
        public const val MIN_FETCH_INTERVAL_MS: Long = 60_000L

        /** A new session starts after at least this long in the background. */
        public const val SESSION_TIMEOUT_MS: Long = 30 * 60_000L
        public const val MAX_TRIGGER_VALUE_LENGTH: Int = 256

        private val NAME = Regex("^[A-Za-z0-9_.:-]{1,64}$")

        public fun isValidName(name: String): Boolean = NAME.matches(name)
    }
}
