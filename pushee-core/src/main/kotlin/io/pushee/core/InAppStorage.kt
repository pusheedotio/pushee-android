package io.pushee.core

/** The cached list of `GET .../in-app-messages`: survives restarts so messages show offline. */
@InternalPusheeApi
public data class InAppCache(
    /** The subscriber the list was fetched for. A list of another subscriber is not used. */
    val subscriberId: String?,
    val etag: String?,
    /** The response body as JSON text. */
    val body: String,
)

/**
 * In-app state in the SDK's [SecureStore]: the cached list, the per-message state and the session
 * counter. Read and written on the SDK thread only. Failed reads count as "nothing stored", failed
 * writes are ignored: the worst case is a message shown once more or fetched again.
 */
@InternalPusheeApi
public class InAppStorage(private val store: SecureStore) {
    public fun cache(): InAppCache? {
        val map = Json.parseOrNull(read(CACHE)) as? Map<*, *> ?: return null
        val body = map["body"] as? String ?: return null
        return InAppCache(map["subscriber_id"] as? String, map["etag"] as? String, body)
    }

    public fun saveCache(cache: InAppCache?) {
        if (cache == null) {
            delete(CACHE)
            return
        }
        write(CACHE, Json.encode(mapOf("subscriber_id" to cache.subscriberId, "etag" to cache.etag, "body" to cache.body)))
    }

    public fun states(): Map<String, InAppMessageState> {
        val map = Json.parseOrNull(read(STATE)) as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, InAppMessageState>()
        for ((id, raw) in map) {
            val entry = raw as? Map<*, *> ?: continue
            out[id.toString()] = InAppMessageState(
                shownCount = (entry["shown_count"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
                lastShownAt = (entry["last_shown_at"] as? Number)?.toLong(),
                lastSession = (entry["last_session"] as? Number)?.toInt(),
            )
        }
        return out
    }

    public fun saveStates(states: Map<String, InAppMessageState>) {
        // Keep the most recently shown ones.
        val kept = if (states.size <= MAX_STATES) states.entries else {
            states.entries.sortedByDescending { it.value.lastShownAt ?: Long.MIN_VALUE }.take(MAX_STATES)
        }
        if (kept.isEmpty()) {
            delete(STATE)
            return
        }
        val json = LinkedHashMap<String, Any?>()
        for ((id, s) in kept) json[id] = mapOf("shown_count" to s.shownCount, "last_shown_at" to s.lastShownAt, "last_session" to s.lastSession)
        write(STATE, Json.encode(json))
    }

    /** The number of the current session; increases by one at every session start, across restarts. */
    public fun session(): Int = read(SESSION)?.toIntOrNull() ?: 0

    public fun saveSession(session: Int): Unit = write(SESSION, session.toString())

    /** Counts an impression: shown count + 1, last shown = now, shown in this session. */
    public fun recordImpression(messageId: String, now: Long, session: Int) {
        val all = LinkedHashMap(states())
        val current = all[messageId] ?: InAppMessageState()
        all[messageId] = InAppMessageState(current.shownCount + 1, now, session)
        saveStates(all)
    }

    private fun read(key: String): String? = try {
        store.get(key)
    } catch (e: StorageException) {
        null
    }

    private fun write(key: String, value: String) {
        try {
            store.set(key, value)
        } catch (e: StorageException) {
            // see the class comment
        }
    }

    private fun delete(key: String) {
        try {
            store.delete(key)
        } catch (e: StorageException) {
            // see the class comment
        }
    }

    public companion object {
        public const val CACHE: String = "pushee_iam_cache"
        public const val STATE: String = "pushee_iam_state"
        public const val SESSION: String = "pushee_iam_session"

        /** Per-message states kept at most (the most recently shown win). */
        public const val MAX_STATES: Int = 200
    }
}
