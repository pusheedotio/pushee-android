package io.pushee.core

import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ThreadLocalRandom

/** Settings the engine is created with. */
public class EngineConfig(
    public val appKey: String,
    /** Overrides the running app's application id (`app_identifier`). */
    public val appIdentifier: String? = null,
    /** Privacy consent: when true nothing is sent, and nothing that would be sent is stored, until consent is given. */
    public val consentRequired: Boolean = false,
    public val identityHashProvider: IdentityHashProvider? = null,
)

/**
 * The platform-independent SDK: credentials, registration, the queue of device calls with the
 * contract's retry rules, custom events, attribution and the notification listeners. Everything
 * runs on [scheduler]'s single thread; public methods may be called from any thread.
 *
 * A port of the Expo SDK's client (sdks/react-native-expo/src/client.ts) with the same wire
 * behaviour, plus privacy consent, the in-app push opt-out, and a queue persisted in the
 * encrypted store so calls survive the app being killed.
 */
@OptIn(InternalPusheeApi::class)
public class PusheeEngine(
    private val config: EngineConfig,
    private val platform: PusheePlatform,
    private val store: SecureStore,
    transport: HttpTransport,
    private val scheduler: PusheeScheduler,
    private val callbackExecutor: Executor,
    public val log: PusheeLogger,
    private val random: () -> Double = { ThreadLocalRandom.current().nextDouble() },
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
    private val randomUUID: () -> String = { UUID.randomUUID().toString() },
) {
    private val api = ApiClient(config.appKey, transport)

    // ---- state, confined to the scheduler thread (subscriberId is also read from other threads) ----
    private var started = false
    private var booted = false
    private var consented = false
    private var device: DeviceInfo? = null
    private var appIdentifier = ""
    private var token: String? = null
    private var permitted = false
    private var enabled = false

    @Volatile
    private var credentials: DeviceCredentials? = null

    @Volatile
    public var subscriberId: String? = null
        private set

    @Volatile
    public var pushEnabled: Boolean = true
        private set

    private var externalId: String? = null
    private var identityHash: String? = null
    private var blockedUntil = 0L
    private var lastOpenedId: String? = null
    private var lastOpenedAt = 0L

    private var registerRequested = false
    private var registrationError: PusheeException? = null
    private var limitLogged = false
    private var tokenRecoveryTried = false
    private var recoveringToken = false
    private var identityRefreshDone = false

    private val queue = ArrayList<Op>()
    private var attempt = 0
    private var retryHandle: Cancellable? = null
    private var retryNotBefore = 0L
    private var persistPosted = false
    private var pushEnabledExplicit = false

    // ---- listeners, any thread ----
    private val listenerLock = Any()
    private val receivedListeners = LinkedHashSet<NotificationReceivedListener>()
    private val openedListeners = LinkedHashSet<NotificationOpenedListener>()
    private val undeliveredReceived = ArrayList<PusheeNotification>()
    private val undeliveredOpened = ArrayList<PusheeNotificationOpened>()
    private val extensions = CopyOnWriteArrayList<PusheeExtension>()

    private val extensionContext = object : PusheeExtensionContext {
        override val subscriberId: String? get() = this@PusheeEngine.subscriberId
        override fun deviceRequest(method: String, pathSuffix: String, body: Any?): ApiOutcome {
            val id = subscriberId ?: return ApiOutcome.Fail(0, emptyList())
            val secret = credentials?.deviceSecret ?: return ApiOutcome.Fail(0, emptyList())
            return api.send(ApiRequest(method, "/api/v1/sdk/devices/${ApiClient.segment(id)}/${pathSuffix.trimStart('/')}", body, secret))
        }
    }

    // ---- inbox: calls waiting for the next registration (scheduler thread) ----
    private val registrationWaiters = ArrayList<RegistrationWaiter>()
    private val inboxClient = EngineInbox(this, callbackExecutor, log)

    /** The Message Center (inbox). */
    public val inbox: PusheeInbox get() = inboxClient

    private val allowed: Boolean get() = !config.consentRequired || consented

    // ------------------------------------------------------------------------------------------
    // Public API (any thread)
    // ------------------------------------------------------------------------------------------

    /** Loads the state and registers (contract rule 7: on every launch). Idempotent. */
    public fun start(): Unit = onEngine {
        if (started) return@onEngine
        started = true
        consented = !config.consentRequired || read(StoreKeys.CONSENT_GIVEN) == "true"
        if (!pushEnabledExplicit) pushEnabled = read(StoreKeys.PUSH_ENABLED) != "false"
        device = platform.deviceInfo()
        appIdentifier = config.appIdentifier ?: device!!.appIdentifier
        permitted = platform.notificationsPermitted()
        enabled = permitted && pushEnabled
        if (allowed) {
            boot()
        } else {
            log.info("Waiting for privacy consent (setConsentGiven); nothing is sent until then.")
        }
    }

    /**
     * Sets the external id (your user id). Pass [identityHash] (HMAC-SHA256 of the external id
     * with the project's identity secret, computed by YOUR server) when the project uses identity
     * verification. Completes once the server accepted it; while offline it waits in the queue.
     */
    public fun login(externalId: String, identityHash: String? = null): PusheeTask<IdentityResult> {
        val id: String
        val hash: String?
        try {
            id = Validation.externalId(externalId)
            hash = Validation.identityHash(identityHash)
        } catch (e: PusheeException) {
            return failed(e)
        }
        val task = newTask<IdentityResult>()
        onEngine {
            persistIdentity(id, hash)
            enqueue(Op.Identity(id, hash, hashRefreshed = false, task = task))
        }
        return task
    }

    /** Clears the external id and removes [removeTags]. The device stays registered with its secret. */
    public fun logout(removeTags: List<String> = emptyList()): PusheeTask<IdentityResult> {
        val removals = if (removeTags.isEmpty()) null else try {
            Validation.tags(removeTags.associateWith { null })
        } catch (e: PusheeException) {
            return failed(e)
        }
        val task = newTask<IdentityResult>()
        onEngine {
            persistIdentity(null, null)
            enqueue(Op.Identity(null, null, hashRefreshed = false, task = task))
            if (removals != null) enqueue(Op.Tags(removals, null))
        }
        return task
    }

    /** Merges tags (`null` removes a key). Completes with the device's complete tag set. */
    public fun setTags(tags: Map<String, Any?>): PusheeTask<Map<String, String>> {
        val copy = try {
            Validation.tags(tags)
        } catch (e: PusheeException) {
            log.warn("setTags: ${e.message}")
            return failed(e)
        }
        val task = newTask<Map<String, String>>()
        onEngine { enqueue(Op.Tags(copy, task)) }
        return task
    }

    public fun removeTags(keys: List<String>): PusheeTask<Map<String, String>> = setTags(keys.associateWith { null })

    /**
     * Tracks a custom event (`purchase`, `level_up`). Validated at once: an invalid event fails
     * and is never queued. Events are batched (up to 50 per request), wait until the device is
     * registered and the network answers, and are dropped after 24 hours. An event tracked within
     * 24 hours after the user opened a Pushee notification carries that notification's id.
     */
    public fun trackEvent(name: String, properties: Map<String, Any?>? = null, value: Double? = null): PusheeTask<Unit> {
        try {
            Validation.customEvent(name, properties, value, null)
        } catch (e: PusheeException) {
            log.warn("trackEvent: ${e.message} The event was not queued.")
            return failed(e)
        }
        val task = newTask<Unit>()
        onEngine {
            if (!allowed) {
                task.fail(consentError())
                return@onEngine
            }
            val event = Validation.customEvent(name, properties, value, attributedNotification())
            enqueueCustom(Op.Custom(event, scheduler.now(), task))
        }
        return task
    }

    /**
     * Reports a delivery event for a Pushee notification id. The SDK already reports `received`
     * (foreground pushes) and `clicked` (taps); use this for custom flows only.
     */
    public fun trackNotificationEvent(notificationId: String, type: PusheeEventType, action: String? = null): PusheeTask<Unit> {
        try {
            Validation.notificationEvent(notificationId, action)
        } catch (e: PusheeException) {
            return failed(e)
        }
        val task = newTask<Unit>()
        onEngine {
            if (type != PusheeEventType.RECEIVED) rememberOpen(notificationId)
            enqueueEvent(notificationId, type, action, task)
        }
        return task
    }

    /** Privacy consent (only with `consentRequired`). Persisted; revoking stops all requests but deletes nothing on the server. */
    public fun setConsentGiven(given: Boolean): Unit = onEngine {
        if (!config.consentRequired) {
            log.debug("setConsentGiven has no effect: consentRequired is false.")
            return@onEngine
        }
        write(StoreKeys.CONSENT_GIVEN, if (given) "true" else "false")
        if (consented == given) return@onEngine
        consented = given
        if (given) {
            if (started) boot()
            markDirty()
            kick()
        } else {
            retryHandle?.cancel()
            retryHandle = null
            delete(StoreKeys.OUTBOX)
            log.info("Consent revoked: the SDK sends nothing until consent is given again.")
        }
    }

    /** The in-app push opt-out: `notifications_enabled` is `permission && enabled` (contract rule 13). */
    public fun setPushEnabled(enabled: Boolean): Unit = onEngine {
        pushEnabled = enabled
        pushEnabledExplicit = true
        if (allowed) write(StoreKeys.PUSH_ENABLED, if (enabled) "true" else "false")
        if (started) updateEnabled()
    }

    /** The platform delivered a (possibly new) push token. */
    public fun onPushToken(newToken: String?): Unit = onEngine {
        val t = newToken?.trim()
        if (t.isNullOrEmpty() || t == token) return@onEngine
        token = t
        log.debug("The platform delivered a push token; registering.")
        requestRegistration()
    }

    /** The app came to the foreground: re-check the permission (rule 13) and retry waiting calls. */
    public fun onForeground(): Unit = onEngine {
        refreshPermissionNow()
        retryNow()
        if (allowed && booted) extensions.forEach { safely { it.onForeground(extensionContext) } }
        if (subscriberId != null) inboxClient.refreshUnreadCount()
    }

    /** The network came back: retry waiting calls now, except while a 429's Retry-After runs. */
    public fun onNetworkAvailable(): Unit = onEngine { retryNow() }

    /** Re-reads the notification permission (after a permission prompt) and registers again when it changed. */
    public fun refreshPermission(): Unit = onEngine { refreshPermissionNow() }

    /** Whether notifications can currently be shown, as last read. */
    public fun notificationsPermitted(): Boolean = platform.notificationsPermitted()

    /** A Pushee push arrived while the app was running: report `received` and tell the listeners. */
    public fun handleReceived(notification: PusheeNotification) {
        val id = notification.notificationId
        if (id != null) {
            onEngine {
                if (allowed) enqueueEvent(id, PusheeEventType.RECEIVED, null, null)
                // A Pushee push may have put a message into the inbox.
                if (subscriberId != null) inboxClient.refreshUnreadCount()
            }
        }
        dispatchReceived(notification)
    }

    /** The user tapped a push (or an action button): report `clicked` and tell the listeners. */
    public fun handleOpened(event: PusheeNotificationOpened) {
        val id = event.notification.notificationId
        if (id != null) {
            onEngine {
                rememberOpen(id)
                // Sequence step 4: `clicked` with `action` for a button; it implies opened and received.
                if (allowed) enqueueEvent(id, PusheeEventType.CLICKED, event.actionId, null)
            }
        }
        dispatchOpened(event)
    }

    /** Asks the extensions whether one of them consumes a push (it is then not shown). */
    public fun extensionConsumesPush(data: Map<String, String>): Boolean =
        allowed && extensions.any { ext -> safely { ext.onPushReceived(extensionContext, data) } == true }

    @InternalPusheeApi
    public fun addExtension(extension: PusheeExtension) {
        extensions.add(extension)
    }

    public fun addNotificationReceivedListener(listener: NotificationReceivedListener): PusheeSubscription {
        val backlog = synchronized(listenerLock) {
            receivedListeners.add(listener)
            ArrayList(undeliveredReceived).also { undeliveredReceived.clear() }
        }
        backlog.forEach { n -> callbackExecutor.execute { safely { listener.onNotificationReceived(n) } } }
        return PusheeSubscription { synchronized(listenerLock) { receivedListeners.remove(listener) } }
    }

    public fun addNotificationOpenedListener(listener: NotificationOpenedListener): PusheeSubscription {
        val backlog = synchronized(listenerLock) {
            openedListeners.add(listener)
            ArrayList(undeliveredOpened).also { undeliveredOpened.clear() }
        }
        backlog.forEach { e -> callbackExecutor.execute { safely { listener.onNotificationOpened(e) } } }
        return PusheeSubscription { synchronized(listenerLock) { openedListeners.remove(listener) } }
    }

    /** Completes when the queue has nothing left to do right now. */
    public fun flush(): PusheeTask<Unit> {
        val task = newTask<Unit>()
        onEngine {
            drain()
            task.succeed(Unit)
        }
        return task
    }

    // ------------------------------------------------------------------------------------------
    // In-app messages (called by PusheeInAppMessages on the SDK thread)
    // ------------------------------------------------------------------------------------------

    /** Consent given (or not required) and the SDK started: in-app messages may be fetched, shown and reported. SDK thread. */
    @InternalPusheeApi
    public val inAppAllowed: Boolean get() = allowed && booted

    /**
     * `GET /api/v1/sdk/devices/{id}/in-app-messages` with `If-None-Match: [etag]`. Runs on the SDK
     * thread and blocks it. No retry: errors fall back to the cached list. A 401 registers again
     * (same token, same secret) and retries once (contract, Recovering from 401).
     */
    @InternalPusheeApi
    public fun fetchInAppMessages(etag: String?, language: String?): InAppFetch {
        if (!inAppAllowed || credentials == null) return InAppFetch.NotRegistered
        var outcome = sendInAppFetch(etag, language) ?: return InAppFetch.NotRegistered
        if (outcome is ApiOutcome.Unauthenticated) {
            // Re-register inline only when the queue is not waiting for a retry or a new token;
            // otherwise the queue registers on its own schedule and this fetch uses the cache.
            if (token == null || retryHandle != null || recoveringToken) {
                registerRequested = true
                kick()
                return InAppFetch.Failed
            }
            log.warn("The server answered 401 to the in-app messages fetch; registering again and retrying once.")
            registerOnce()
            if (subscriberId == null) return InAppFetch.Failed
            outcome = sendInAppFetch(etag, language) ?: return InAppFetch.Failed
            if (outcome is ApiOutcome.Unauthenticated) {
                log.error("The server answered 401 to the in-app messages fetch again; using the cached list.")
                return InAppFetch.Failed
            }
        }
        val sid = subscriberId ?: return InAppFetch.Failed
        return when {
            outcome is ApiOutcome.Ok && outcome.status == 304 -> InAppFetch.NotModified(sid)
            outcome is ApiOutcome.Ok -> InAppFetch.Modified(outcome.body, outcome.headers["etag"], sid)
            outcome is ApiOutcome.Fail -> {
                log.warn("The in-app messages fetch failed with ${outcome.status}; using the cached list.")
                InAppFetch.Failed
            }
            else -> InAppFetch.Failed
        }
    }

    private fun sendInAppFetch(etag: String?, language: String?): ApiOutcome? {
        val sid = subscriberId ?: return null
        val secret = credentials?.deviceSecret ?: return null
        var path = "/api/v1/sdk/devices/${ApiClient.segment(sid)}/in-app-messages"
        if (!language.isNullOrEmpty()) path += "?language=" + ApiClient.segment(language)
        val headers = if (etag.isNullOrEmpty()) emptyMap() else mapOf("If-None-Match" to etag)
        return api.send(ApiRequest("GET", path, null, secret, headers))
    }

    /**
     * Queues an in-app message event: sent with the queue's retry rules (backoff, one
     * re-registration on 401), persisted, dropped after [IN_APP_EVENT_TTL_MS]. Without consent nothing is queued.
     */
    @InternalPusheeApi
    public fun sendInAppEvent(messageId: String, type: PusheeInAppEventType, buttonId: String?): Unit = onEngine {
        if (!allowed) return@onEngine
        val queued = queue.filterIsInstance<Op.InApp>()
        if (queued.size >= MAX_QUEUED_IN_APP_EVENTS) queue.remove(queued.first())
        enqueue(Op.InApp(messageId, type, if (type == PusheeInAppEventType.CLICK) buttonId else null, scheduler.now()))
    }

    /** Cancels a pending retry timer (tests, process teardown). */
    public fun shutdown(): Unit = onEngine {
        retryHandle?.cancel()
        retryHandle = null
    }

    // ------------------------------------------------------------------------------------------
    // Launch
    // ------------------------------------------------------------------------------------------

    private fun boot() {
        if (booted) return
        booted = true
        val creds = try {
            Credentials.loadOrCreate(store, randomBytes, randomUUID)
        } catch (e: PusheeException) {
            registrationError = e
            log.error(e.message ?: "Secure storage failed.")
            rejectAll(e)
            return
        }
        credentials = creds
        loadState()
        requestRegistration()
        platform.fetchPushToken { t ->
            if (t.isNullOrEmpty()) {
                onEngine { if (token == null) log.info("No push token yet; registering when the platform delivers one.") }
            } else {
                onPushToken(t)
            }
        }
    }

    private fun loadState() {
        subscriberId = read(StoreKeys.SUBSCRIBER_ID)
        blockedUntil = read(StoreKeys.BLOCKED_UNTIL)?.toLongOrNull() ?: 0L
        parseLastOpened(read(StoreKeys.LAST_OPENED))?.let { (id, at) ->
            // A tap seen earlier in this launch may already have set a newer one.
            if (lastOpenedId == null || at > lastOpenedAt) {
                lastOpenedId = id
                lastOpenedAt = at
            }
        }
        val deferredIdentity = queue.lastOrNull { it is Op.Identity } as Op.Identity?
        if (deferredIdentity != null) {
            // A login/logout made before the SDK could store anything wins over the stored identity.
            persistIdentity(deferredIdentity.externalId, deferredIdentity.identityHash)
        } else {
            externalId = read(StoreKeys.EXTERNAL_ID)
            identityHash = read(StoreKeys.IDENTITY_HASH)
        }
        val restored = Op.decodeAll(read(StoreKeys.OUTBOX))
        if (restored.isNotEmpty()) {
            log.debug("Restored ${restored.size} queued call(s) from the previous run.")
            queue.addAll(0, restored)
        }
        markDirty()
    }

    // ------------------------------------------------------------------------------------------
    // Queue
    // ------------------------------------------------------------------------------------------

    private fun enqueue(op: Op) {
        queue.add(op)
        markDirty()
        kick()
    }

    private fun enqueueEvent(notification: String, type: PusheeEventType, action: String?, task: PusheeTask<Unit>?) {
        if (!allowed) {
            task?.fail(consentError())
            return
        }
        val events = queue.filterIsInstance<Op.Event>()
        if (events.size >= MAX_QUEUED_EVENTS) {
            val oldest = events.first()
            queue.remove(oldest)
            oldest.task?.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Event dropped: too many queued events."))
        }
        enqueue(Op.Event(notification, type, action, scheduler.now(), task))
    }

    private fun enqueueCustom(op: Op.Custom) {
        val custom = queue.filterIsInstance<Op.Custom>()
        if (custom.size >= MAX_QUEUED_CUSTOM_EVENTS) {
            val oldest = custom.first()
            queue.remove(oldest)
            log.warn("More than $MAX_QUEUED_CUSTOM_EVENTS custom events are waiting; the oldest was dropped.")
            oldest.task?.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Event dropped: too many queued events."))
        }
        enqueue(op)
    }

    private fun persistIdentity(id: String?, hash: String?) {
        externalId = id
        identityHash = hash
        if (!allowed || !booted) return
        try {
            if (id == null) store.delete(StoreKeys.EXTERNAL_ID) else store.set(StoreKeys.EXTERNAL_ID, id)
            if (hash == null) store.delete(StoreKeys.IDENTITY_HASH) else store.set(StoreKeys.IDENTITY_HASH, hash)
        } catch (e: StorageException) {
            log.warn("Could not persist the identity; it is sent now but not refreshed after a restart.")
        }
    }

    /** Writes the queue once per engine task, however many changes it made. */
    private fun markDirty() {
        if (persistPosted || !allowed || !booted) return
        persistPosted = true
        scheduler.execute {
            persistPosted = false
            if (!allowed || !booted) return@execute
            try {
                if (queue.isEmpty()) store.delete(StoreKeys.OUTBOX) else store.set(StoreKeys.OUTBOX, Op.encodeAll(queue))
            } catch (e: StorageException) {
                log.warn("Could not persist the queue; waiting calls are lost if the app is killed.")
            }
        }
    }

    private fun requestRegistration() {
        if (credentials == null || !allowed) return
        if (blockedUntil > scheduler.now()) {
            log.debug("Registration is paused after a subscriber_limit_reached answer.")
            failRegistrationIfUnregistered(limitError())
            return
        }
        registerRequested = true
        registrationError = null
        kick()
    }

    private fun kick() {
        scheduler.execute { drain() }
    }

    private fun drain() {
        while (true) {
            if (!allowed || !booted) return
            if (credentials == null) {
                registrationError?.let { rejectAll(it) }
                return
            }
            if (retryHandle != null || recoveringToken) return

            if (registerRequested && token != null) {
                if (!registerOnce()) return
                continue
            }

            val op = queue.firstOrNull() ?: return
            val sid = subscriberId
            if (sid == null) {
                val error = registrationError ?: return // waiting for a token or a registration retry
                rejectAll(error)
                continue
            }

            if (op is Op.Event && scheduler.now() - op.createdAt > EVENT_TTL_MS) {
                queue.removeAt(0)
                markDirty()
                op.task?.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Event dropped: it waited longer than an hour."))
                continue
            }

            if (op is Op.InApp && scheduler.now() - op.createdAt > IN_APP_EVENT_TTL_MS) {
                queue.removeAt(0)
                markDirty()
                log.debug("An in-app message event waited too long and was dropped.")
                continue
            }

            if (op is Op.Custom) {
                if (!sendCustomBatch(sid)) return
                continue
            }

            val outcome = api.send(requestFor(op, sid))
            if (outcome is ApiOutcome.Retry) {
                scheduleRetry(outcome.retryAfterSeconds)
                return
            }
            attempt = 0
            settle(op, outcome)
        }
    }

    private fun requestFor(op: Op, subscriberId: String): ApiRequest {
        val secret = credentials!!.deviceSecret
        val id = ApiClient.segment(subscriberId)
        return when (op) {
            is Op.Identity -> {
                val body = LinkedHashMap<String, Any?>()
                body["external_id"] = op.externalId
                op.identityHash?.let { body["identity_hash"] = it.lowercase() }
                ApiRequest("PUT", "/api/v1/sdk/devices/$id/identity", body, secret)
            }
            is Op.Tags -> ApiRequest("PUT", "/api/v1/sdk/devices/$id/tags", mapOf("tags" to op.tags), secret)
            is Op.Event -> {
                val body = LinkedHashMap<String, Any?>()
                body["subscriber"] = subscriberId
                body["notification"] = op.notification
                body["type"] = op.type.wireName
                op.action?.let { body["action"] = it }
                ApiRequest("POST", "/api/v1/sdk/events", body, secret)
            }
            is Op.InApp -> {
                val body = LinkedHashMap<String, Any?>()
                body["type"] = op.type.wireName
                op.buttonId?.takeIf { it.isNotEmpty() }?.let { body["button_id"] = it }
                ApiRequest("POST", "/api/v1/sdk/devices/$id/in-app-messages/${ApiClient.segment(op.messageId)}/events", body, secret)
            }
            is Op.Custom -> error("custom events are sent in batches")
        }
    }

    /** Sends the custom events at the head of the queue as one batch. Returns false when a retry was scheduled. */
    private fun sendCustomBatch(subscriberId: String): Boolean {
        val batch = ArrayList<Op.Custom>()
        var i = 0
        while (i < queue.size && batch.size < Validation.MAX_EVENTS_PER_REQUEST) {
            val op = queue[i] as? Op.Custom ?: break
            if (scheduler.now() - op.createdAt > CUSTOM_EVENT_TTL_MS) {
                queue.removeAt(i)
                markDirty()
                log.debug("A custom event waited longer than 24 hours and was dropped.")
                op.task?.fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Event dropped: it waited longer than 24 hours."))
                continue
            }
            batch.add(op)
            i++
        }
        if (batch.isEmpty()) return true

        val outcome = api.send(
            ApiRequest(
                "POST",
                "/api/v1/sdk/devices/${ApiClient.segment(subscriberId)}/events",
                mapOf("events" to batch.map { it.event }),
                credentials!!.deviceSecret,
            ),
        )
        if (outcome is ApiOutcome.Retry) {
            scheduleRetry(outcome.retryAfterSeconds)
            return false
        }
        attempt = 0

        if (outcome is ApiOutcome.Unauthenticated && token != null && batch.any { !it.reauthed }) {
            // Same as the other device routes: register again, then retry the batch once.
            batch.forEach { it.reauthed = true }
            log.warn("The server answered 401 to a custom events call; registering again and retrying once.")
            registerRequested = true
            return true
        }

        queue.removeAll(batch.toSet())
        markDirty()
        val error = when (outcome) {
            is ApiOutcome.Ok -> {
                batch.forEach { it.task?.succeed(Unit) }
                return true
            }
            is ApiOutcome.Unauthenticated -> {
                log.error("The server answered 401 to a custom events call again; ${batch.size} event(s) dropped.")
                PusheeException(PusheeErrorCode.UNAUTHENTICATED, "Unauthenticated.", 401)
            }
            is ApiOutcome.Fail -> {
                // A 422 rejects the whole batch and stores nothing; retrying it cannot help.
                val list = if (outcome.fields.isNotEmpty()) " (fields: ${outcome.fields.joinToString()})" else ""
                log.error("The server rejected a batch of ${batch.size} custom event(s) with ${outcome.status}$list; it is dropped, not retried.")
                PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with ${outcome.status}.", outcome.status, outcome.fields)
            }
            else -> PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with 402.", 402)
        }
        batch.forEach { it.task?.fail(error) }
        return true
    }

    private fun settle(op: Op, outcome: ApiOutcome) {
        if (outcome is ApiOutcome.Unauthenticated) {
            if (!op.reauthed && token != null) {
                // Deactivated device or a secret mismatch: register again (same token, same secret),
                // then retry this call once. A second 401 is final (contract, Recovering from 401).
                op.reauthed = true
                log.warn("The server answered 401 to a ${op.kind} call; registering again and retrying once.")
                registerRequested = true
                return
            }
            queue.remove(op)
            markDirty()
            log.error("The server answered 401 to a ${op.kind} call again; giving up on it.")
            op.failTask(PusheeException(PusheeErrorCode.UNAUTHENTICATED, "Unauthenticated.", 401))
            return
        }

        if (outcome is ApiOutcome.Ok) {
            queue.remove(op)
            markDirty()
            val body = outcome.body as? Map<*, *>
            when (op) {
                is Op.Identity -> op.task?.succeed(
                    IdentityResult(
                        subscriberId = body?.get("id") as? String ?: subscriberId.orEmpty(),
                        externalId = body?.get("external_id") as? String,
                        identityVerified = body?.get("identity_verified") == true,
                    ),
                )
                is Op.Tags -> {
                    // Contract: values that do not fit a declared attribute type are left out, not a 422.
                    val rejected = (body?.get("rejected_tags") as? List<*>)?.filterIsInstance<String>()?.filter { it.isNotEmpty() }.orEmpty()
                    if (rejected.isNotEmpty()) {
                        log.warn("Tags left out because their value does not fit the type declared for them in the project: ${rejected.sorted().joinToString(", ")}.")
                    }
                    op.task?.succeed(
                        (body?.get("tags") as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v.toString() } ?: emptyMap(),
                    )
                }
                is Op.Event -> op.task?.succeed(Unit)
                is Op.Custom -> op.task?.succeed(Unit)
                is Op.InApp -> Unit
            }
            return
        }

        if (outcome is ApiOutcome.Fail && op is Op.Identity && outcome.status == 422 && "identity_hash" in outcome.fields) {
            // Contract: a 422 on identity_hash means "ask your server for a fresh hash" (secret
            // rotated), not "retry the same request".
            if (!op.hashRefreshed && config.identityHashProvider != null && op.externalId != null) {
                op.hashRefreshed = true
                val fresh = fetchHash(op.externalId)
                if (fresh != null && fresh != op.identityHash) {
                    op.identityHash = fresh
                    if (externalId == op.externalId) persistIdentity(op.externalId, fresh)
                    markDirty()
                    return // retried by the loop
                }
            }
            log.error("The server rejected the identity hash (422). Your backend must hand out a hash of the CURRENT identity secret.")
        } else if (outcome is ApiOutcome.Fail) {
            val fields = if (outcome.fields.isNotEmpty()) " (fields: ${outcome.fields.joinToString()})" else ""
            log.error("The server rejected a ${op.kind} call with ${outcome.status}$fields; it is not retried.")
        }
        queue.remove(op)
        markDirty()
        val status = (outcome as? ApiOutcome.Fail)?.status ?: 402
        val fields = (outcome as? ApiOutcome.Fail)?.fields ?: emptyList()
        op.failTask(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with $status.", status, fields))
    }

    private fun fetchHash(externalId: String): String? {
        val provider = config.identityHashProvider ?: return null
        return try {
            provider.identityHash(externalId)?.takeIf { Validation.isIdentityHash(it) }
        } catch (e: Exception) {
            log.warn("identityHashProvider threw; continuing without a fresh hash.")
            null
        }
    }

    private fun scheduleRetry(retryAfterSeconds: Long?) {
        val wait = (retryAfterSeconds ?: 0L) * 1000
        val delay = wait + Backoff.delay(attempt, random)
        attempt += 1
        retryNotBefore = scheduler.now() + wait
        log.debug("Request failed temporarily; retrying in ${Math.round(delay / 1000.0)} s.")
        retryHandle = scheduler.schedule(delay) {
            retryHandle = null
            drain()
        }
    }

    private fun retryNow() {
        if (retryHandle != null && scheduler.now() >= retryNotBefore) {
            retryHandle?.cancel()
            retryHandle = null
            kick()
        }
    }

    private fun rejectAll(error: PusheeException) {
        if (queue.isEmpty()) return
        val ops = ArrayList(queue)
        queue.clear()
        markDirty()
        ops.forEach { it.failTask(error) }
    }

    private fun failRegistrationIfUnregistered(error: PusheeException) {
        registerRequested = false
        rejectRegistrationWaiters(error)
        if (subscriberId == null) {
            registrationError = error
            kick()
        }
    }

    // ------------------------------------------------------------------------------------------
    // Inbox calls (interactive: never queued, a few retries, then the caller decides)
    // ------------------------------------------------------------------------------------------

    /** Runs [block] on the engine thread (the inbox keeps its state there). */
    internal fun runOnEngine(block: () -> Unit): Unit = onEngine(block)

    /**
     * One call under `/api/v1/sdk/devices/{id}/inbox`[suffix]. [done] runs once, on the engine
     * thread, with the answer (2xx or a final 4xx) or the error that ended the call.
     */
    internal fun inboxRequest(method: String, suffix: String, done: (InboxReply) -> Unit): Unit =
        onEngine { InboxCall(method, suffix, done).run() }

    private inner class InboxCall(val method: String, val suffix: String, val done: (InboxReply) -> Unit) {
        private var attempt = 0
        private var reauthed = false

        fun run() {
            if (!started) return fail(PusheeException(PusheeErrorCode.NOT_INITIALIZED, "The SDK has not started."))
            if (!allowed) return fail(consentError())
            val sid = subscriberId
            val creds = credentials
            if (sid == null || creds == null) {
                // Right after launch: wait (bounded) for the first registration.
                val error = registrationError
                if (error != null || (booted && creds == null)) return fail(error ?: notRegisteredError())
                awaitRegistration()
                return
            }
            val outcome = api.send(ApiRequest(method, "/api/v1/sdk/devices/${ApiClient.segment(sid)}/inbox$suffix", null, creds.deviceSecret))
            when (outcome) {
                is ApiOutcome.Ok -> done(InboxReply.Ok(outcome.status, outcome.body))
                is ApiOutcome.Fail -> done(InboxReply.Fail(outcome.status, outcome.fields))
                is ApiOutcome.Limit -> fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Request failed with 402.", 402))
                is ApiOutcome.Retry -> {
                    attempt += 1
                    val wait = (outcome.retryAfterSeconds ?: 0L) * 1000
                    if (attempt >= INBOX_MAX_ATTEMPTS || wait > INBOX_MAX_RETRY_AFTER_MS) {
                        val what = outcome.status?.toString() ?: "a network error"
                        log.warn("An inbox call failed temporarily ($what) after $attempt attempt(s); giving up for now.")
                        val message = if (outcome.status == null) "Network error." else "Request failed with ${outcome.status}."
                        fail(PusheeException(PusheeErrorCode.REQUEST_FAILED, message, outcome.status))
                    } else {
                        scheduler.schedule(wait + Backoff.delay(attempt - 1, random)) { run() }
                    }
                }
                ApiOutcome.Unauthenticated -> {
                    if (!reauthed && token != null) {
                        // Same as the other device routes: register again (same token and secret), retry once.
                        reauthed = true
                        log.warn("The server answered 401 to an inbox call; registering again and retrying once.")
                        awaitRegistration()
                        registerRequested = true
                        kick()
                    } else {
                        log.error("The server answered 401 to an inbox call again; giving up on it.")
                        fail(PusheeException(PusheeErrorCode.UNAUTHENTICATED, "Unauthenticated.", 401))
                    }
                }
            }
        }

        private fun awaitRegistration() {
            val waiter = RegistrationWaiter({ run() }, { fail(it) })
            waiter.timer = scheduler.schedule(INBOX_REGISTRATION_WAIT_MS) {
                if (registrationWaiters.remove(waiter)) fail(notRegisteredError())
            }
            registrationWaiters.add(waiter)
        }

        private fun fail(error: PusheeException) = done(InboxReply.Error(error))
    }

    private class RegistrationWaiter(val resume: () -> Unit, val reject: (PusheeException) -> Unit) {
        var timer: Cancellable? = null
    }

    private fun resumeRegistrationWaiters() {
        if (registrationWaiters.isEmpty()) return
        val waiters = ArrayList(registrationWaiters).also { registrationWaiters.clear() }
        waiters.forEach { w ->
            w.timer?.cancel()
            scheduler.execute(w.resume)
        }
    }

    private fun rejectRegistrationWaiters(error: PusheeException) {
        if (registrationWaiters.isEmpty()) return
        val waiters = ArrayList(registrationWaiters).also { registrationWaiters.clear() }
        waiters.forEach { w ->
            w.timer?.cancel()
            w.reject(error)
        }
    }

    private fun notRegisteredError() =
        PusheeException(PusheeErrorCode.NOT_REGISTERED, "The device is not registered yet (no push token or no network).")

    // ------------------------------------------------------------------------------------------
    // Registration
    // ------------------------------------------------------------------------------------------

    /** One registration attempt. Returns false when the loop must stop (retry scheduled, token recovery running). */
    private fun registerOnce(): Boolean {
        val creds = credentials!!
        val currentToken = token!!
        registerRequested = false
        val body = Registration.body(creds, device!!, appIdentifier, currentToken, enabled)
        when (val outcome = api.send(ApiRequest("POST", "/api/v1/sdk/devices", body))) {
            is ApiOutcome.Retry -> {
                registerRequested = true
                scheduleRetry(outcome.retryAfterSeconds)
                return false
            }
            is ApiOutcome.Ok -> {
                attempt = 0
                val parsed = Registration.parseResponse(outcome.body)
                if (parsed == null) {
                    log.error("Registration answered without a subscriber id.")
                    failRegistrationIfUnregistered(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Unexpected registration response.", outcome.status))
                    return true
                }
                val (id, identity) = parsed
                if (id != subscriberId) {
                    subscriberId = id
                    write(StoreKeys.SUBSCRIBER_ID, id, "Could not persist the subscriber id; it is re-learned at the next launch.")
                }
                if (blockedUntil != 0L) {
                    blockedUntil = 0L
                    delete(StoreKeys.BLOCKED_UNTIL)
                }
                refreshIdentityIfNeeded(identity)
                extensions.forEach { safely { it.onRegistered(extensionContext, id) } }
                resumeRegistrationWaiters()
                return true
            }
            is ApiOutcome.Limit -> {
                blockedUntil = scheduler.now() + LIMIT_BACKOFF_MS
                write(StoreKeys.BLOCKED_UNTIL, blockedUntil.toString())
                if (!limitLogged) {
                    limitLogged = true
                    log.error("Registration refused with 402, code ${outcome.code}: the organization's plan admits no more devices. Not retried for an hour. (Developer message; do not show it to users.)")
                }
                failRegistrationIfUnregistered(limitError())
                return true
            }
            is ApiOutcome.Unauthenticated -> {
                if (!tokenRecoveryTried) {
                    // The server knows this FCM token with another secret. A new secret never helps;
                    // a new token does (contract, Recovering from 401). Once per launch.
                    tokenRecoveryTried = true
                    recoveringToken = true
                    log.warn("Registration answered 401: the server knows this FCM token with another device secret. Requesting a new FCM token.")
                    platform.deletePushToken {
                        platform.fetchPushToken { fresh -> onEngine { finishTokenRecovery(fresh?.trim(), currentToken) } }
                    }
                    return false
                }
                log.error("Registration answered 401 and a new FCM token did not help. Check the app key; deleting the subscriber in the dashboard frees the token.")
                failRegistrationIfUnregistered(PusheeException(PusheeErrorCode.UNAUTHENTICATED, "Unauthenticated.", 401))
                return true
            }
            is ApiOutcome.Fail -> {
                val fields = if (outcome.fields.isNotEmpty()) " (fields: ${outcome.fields.joinToString()})" else ""
                val hint = if (outcome.status == 404) " No Android app with this application id exists in the project." else ""
                log.error("Registration failed with ${outcome.status}$fields; it is not retried.$hint")
                failRegistrationIfUnregistered(PusheeException(PusheeErrorCode.REQUEST_FAILED, "Registration failed with ${outcome.status}.", outcome.status, outcome.fields))
                return true
            }
        }
    }

    private fun finishTokenRecovery(fresh: String?, oldToken: String) {
        recoveringToken = false
        if (!fresh.isNullOrEmpty() && fresh != oldToken) {
            token = fresh
            registerRequested = true
        } else {
            log.error("Registration answered 401 and no new FCM token was issued. Deleting the subscriber in the dashboard frees the token.")
            failRegistrationIfUnregistered(PusheeException(PusheeErrorCode.UNAUTHENTICATED, "Unauthenticated.", 401))
        }
        kick()
    }

    /** Registration answered `identity.verified: false`: identify again, once per launch. */
    private fun refreshIdentityIfNeeded(identity: IdentityState) {
        val id = externalId
        if (identity.verified || identityRefreshDone || id == null) return
        if (queue.any { it is Op.Identity }) return // a login/logout is already on its way
        identityRefreshDone = true
        val usesVerification = config.identityHashProvider != null || identityHash != null
        if (!identity.required && !usesVerification) return
        val hash = fetchHash(id) ?: identityHash
        if (hash == null) {
            log.warn("The project requires identity verification but no identity hash is available. Pass an identityHashProvider or an identityHash to login().")
            return
        }
        if (hash != identityHash) persistIdentity(id, hash)
        // The hash was just fetched: a 422 is final for this launch ("once per launch, not in a loop").
        queue.add(0, Op.Identity(id, hash, hashRefreshed = true, task = null))
        markDirty()
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    private fun refreshPermissionNow() {
        permitted = platform.notificationsPermitted()
        updateEnabled()
    }

    private fun updateEnabled() {
        val value = permitted && pushEnabled
        if (value == enabled) return
        enabled = value
        // Rule 13: register again when the value changed.
        requestRegistration()
    }

    private fun rememberOpen(notificationId: String) {
        if (notificationId.isEmpty() || notificationId.length > 64) return
        lastOpenedId = notificationId
        lastOpenedAt = scheduler.now()
        if (allowed && booted) {
            write(StoreKeys.LAST_OPENED, Json.encode(mapOf("id" to notificationId, "at" to lastOpenedAt)))
        }
    }

    /** The notification to attribute a custom event to: the last one opened, within 24 hours. */
    private fun attributedNotification(): String? {
        val id = lastOpenedId ?: return null
        val age = scheduler.now() - lastOpenedAt
        return if (age in 0..ATTRIBUTION_WINDOW_MS) id else null
    }

    private fun dispatchReceived(notification: PusheeNotification) {
        val targets = synchronized(listenerLock) {
            if (receivedListeners.isEmpty()) {
                undeliveredReceived.add(notification)
                while (undeliveredReceived.size > MAX_UNDELIVERED) undeliveredReceived.removeAt(0)
            }
            ArrayList(receivedListeners)
        }
        targets.forEach { l -> callbackExecutor.execute { safely { l.onNotificationReceived(notification) } } }
    }

    private fun dispatchOpened(event: PusheeNotificationOpened) {
        val targets = synchronized(listenerLock) {
            if (openedListeners.isEmpty()) {
                undeliveredOpened.add(event)
                while (undeliveredOpened.size > MAX_UNDELIVERED) undeliveredOpened.removeAt(0)
            }
            ArrayList(openedListeners)
        }
        targets.forEach { l -> callbackExecutor.execute { safely { l.onNotificationOpened(event) } } }
    }

    private fun read(key: String): String? = try {
        store.get(key)
    } catch (e: StorageException) {
        null
    }

    private fun write(key: String, value: String, warning: String? = null) {
        try {
            store.set(key, value)
        } catch (e: StorageException) {
            warning?.let { log.warn(it) }
        }
    }

    private fun delete(key: String) {
        try {
            store.delete(key)
        } catch (e: StorageException) {
            // harmless: the value is overwritten or ignored later
        }
    }

    private fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (e: Throwable) {
        log.error("A listener or extension threw ${e::class.java.simpleName}.")
        null
    }

    private fun onEngine(block: () -> Unit) {
        scheduler.execute(block)
    }

    private fun <T> newTask(): PusheeTask<T> = PusheeTask(callbackExecutor)

    private fun <T> failed(e: PusheeException): PusheeTask<T> = PusheeTask.failed(e, callbackExecutor)

    private fun consentError() = PusheeException(PusheeErrorCode.CONSENT_REQUIRED, "Privacy consent has not been given (setConsentGiven).")

    private fun limitError() = PusheeException(PusheeErrorCode.SUBSCRIBER_LIMIT_REACHED, "The organization's plan admits no more devices.", 402)

    public companion object {
        /** Contract retry rules: after a 402 wait at least one hour before registering this device again. */
        public const val LIMIT_BACKOFF_MS: Long = 60 * 60_000L

        /** Contract rule 15: a `received` hours later is pointless; queued delivery events are dropped after this. */
        public const val EVENT_TTL_MS: Long = 60 * 60_000L
        public const val MAX_QUEUED_EVENTS: Int = 200

        /** Custom events waiting longer than this are dropped. */
        public const val CUSTOM_EVENT_TTL_MS: Long = 24 * 60 * 60_000L
        public const val MAX_QUEUED_CUSTOM_EVENTS: Int = 1_000

        /** Custom events tracked within this time after an open carry that notification id. */
        public const val ATTRIBUTION_WINDOW_MS: Long = 24 * 60 * 60_000L

        /** In-app message events still waiting after this are dropped (they only leave a counter short). */
        public const val IN_APP_EVENT_TTL_MS: Long = 6 * 60 * 60_000L
        public const val MAX_QUEUED_IN_APP_EVENTS: Int = 200

        /**
         * Inbox calls are interactive (a screen waits for them), so they do not join the queue: a
         * network error, 5xx or 429 is retried at most this often in total, then the call fails and
         * the UI offers a retry. A longer `Retry-After` than [INBOX_MAX_RETRY_AFTER_MS] fails at once.
         */
        public const val INBOX_MAX_ATTEMPTS: Int = 3
        public const val INBOX_MAX_RETRY_AFTER_MS: Long = 30_000L

        /** How long an inbox call made right after launch waits for the first registration. */
        public const val INBOX_REGISTRATION_WAIT_MS: Long = 15_000L
        private const val MAX_UNDELIVERED = 20

        private fun parseLastOpened(raw: String?): Pair<String, Long>? {
            val map = Json.parseOrNull(raw) as? Map<*, *> ?: return null
            val id = map["id"] as? String
            val at = (map["at"] as? Number)?.toLong()
            return if (id.isNullOrEmpty() || at == null) null else id to at
        }
    }
}

/** A queued device call. `task` is null for calls restored from storage or made by the SDK itself. */
private sealed class Op {
    var reauthed = false
    abstract val kind: String
    abstract fun failTask(error: PusheeException)
    abstract fun toJson(): Map<String, Any?>

    class Identity(val externalId: String?, var identityHash: String?, var hashRefreshed: Boolean, val task: PusheeTask<IdentityResult>?) : Op() {
        override val kind = "identity"
        override fun failTask(error: PusheeException) {
            task?.fail(error)
        }

        override fun toJson() = mapOf("kind" to kind, "external_id" to externalId, "identity_hash" to identityHash)
    }

    class Tags(val tags: Map<String, Any?>, val task: PusheeTask<Map<String, String>>?) : Op() {
        override val kind = "tags"
        override fun failTask(error: PusheeException) {
            task?.fail(error)
        }

        override fun toJson() = mapOf("kind" to kind, "tags" to tags)
    }

    class Event(val notification: String, val type: PusheeEventType, val action: String?, val createdAt: Long, val task: PusheeTask<Unit>?) : Op() {
        override val kind = "event"
        override fun failTask(error: PusheeException) {
            task?.fail(error)
        }

        override fun toJson() = mapOf("kind" to kind, "notification" to notification, "type" to type.wireName, "action" to action, "created_at" to createdAt)
    }

    class Custom(val event: Map<String, Any?>, val createdAt: Long, val task: PusheeTask<Unit>?) : Op() {
        override val kind = "custom event"
        override fun failTask(error: PusheeException) {
            task?.fail(error)
        }

        override fun toJson() = mapOf("kind" to "custom", "event" to event, "created_at" to createdAt)
    }

    /** `impression`, `click` (with the button id) or `dismiss` of an in-app message. Never has a task. */
    class InApp(val messageId: String, val type: PusheeInAppEventType, val buttonId: String?, val createdAt: Long) : Op() {
        override val kind = "in-app event"
        override fun failTask(error: PusheeException) {}

        override fun toJson() = mapOf("kind" to "in_app", "message" to messageId, "type" to type.wireName, "button_id" to buttonId, "created_at" to createdAt)
    }

    companion object {
        fun encodeAll(ops: List<Op>): String = Json.encode(ops.map { it.toJson() })

        /** Unknown or malformed entries (another SDK version) are skipped, never fatal. */
        fun decodeAll(raw: String?): List<Op> {
            val list = Json.parseOrNull(raw) as? List<*> ?: return emptyList()
            return list.mapNotNull { entry ->
                val map = entry as? Map<*, *> ?: return@mapNotNull null
                when (map["kind"]) {
                    "identity" -> Op.Identity(map["external_id"] as? String, map["identity_hash"] as? String, false, null)
                    "tags" -> (map["tags"] as? Map<*, *>)?.takeIf { it.isNotEmpty() }?.let { tags ->
                        Op.Tags(tags.entries.associate { (k, v) -> k.toString() to v }, null)
                    }
                    "event" -> {
                        val notification = map["notification"] as? String
                        val type = (map["type"] as? String)?.let { PusheeEventType.fromWire(it) }
                        val createdAt = (map["created_at"] as? Number)?.toLong()
                        if (notification == null || type == null || createdAt == null) null
                        else Op.Event(notification, type, map["action"] as? String, createdAt, null)
                    }
                    "custom" -> {
                        @Suppress("UNCHECKED_CAST")
                        val event = map["event"] as? Map<String, Any?>
                        val createdAt = (map["created_at"] as? Number)?.toLong()
                        if (event == null || event["name"] !is String || createdAt == null) null else Op.Custom(event, createdAt, null)
                    }
                    "in_app" -> {
                        val message = map["message"] as? String
                        val type = (map["type"] as? String)?.let { PusheeInAppEventType.fromWire(it) }
                        val createdAt = (map["created_at"] as? Number)?.toLong()
                        if (message.isNullOrEmpty() || type == null || createdAt == null) null
                        else Op.InApp(message, type, map["button_id"] as? String, createdAt)
                    }
                    else -> null
                }
            }
        }
    }
}
