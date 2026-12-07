package io.pushee.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * One message of the Message Center (inbox), as the contract's message object describes it.
 * [title], [body], [imageUrl] and [data] are rendered for this recipient (language, merge tags).
 */
public data class PusheeInboxMessage(
    /** The inbox message id (pass it to markRead / markUnread / delete). */
    val id: String,
    /** The Pushee notification id, the same as in the push payload. */
    val notificationId: String,
    val title: String,
    val body: String?,
    /** An `https` URL, or null. Anything else the server might send is dropped. */
    val imageUrl: String?,
    /** The notification's `data` (for example a `deep_link`), or null. */
    val data: Map<String, Any?>?,
    val read: Boolean,
    /** When it was first read (ISO 8601, UTC); null while unread. */
    val readAt: String?,
    /** When it was put into the inbox (ISO 8601, UTC). */
    val createdAt: String,
) {
    /** `data.deep_link` when it is a string. */
    val deepLink: String? get() = data?.get("deep_link") as? String

    /** [createdAt] in milliseconds since the epoch, or null when it cannot be read. */
    val createdAtMillis: Long? get() = InboxWire.parseTimestamp(createdAt)
}

/** One page of the inbox, newest first. */
public data class PusheeInboxPage(
    val messages: List<PusheeInboxMessage>,
    /** Pass it as `cursor` to load the next (older) page; null on the last page. Opaque. */
    val nextCursor: String?,
    /** Unread messages in the whole inbox (not only this page). */
    val unreadCount: Int,
)

/** Called on the main thread with the inbox's unread count. */
public fun interface InboxUnreadCountListener {
    public fun onUnreadCountChanged(count: Int)
}

/**
 * The Message Center: the messages of notifications sent with `"inbox": true`. A device whose
 * external id is verified shares one inbox with the user's other verified devices; any other
 * device reads its own.
 *
 * Inbox calls are interactive (a screen waits for them), so they never join the offline queue: a
 * network error, 5xx or 429 is retried a few times with backoff (honouring `Retry-After` up to
 * 30 seconds), then the task fails and the UI offers a retry. A 401 registers again once and
 * repeats the call. A call made right after launch waits up to 15 seconds for the first
 * registration. Opening a message from the inbox does not report a push `opened` event.
 */
public interface PusheeInbox {
    /** One page, newest first. Pass the previous page's [PusheeInboxPage.nextCursor] as [cursor] for the next one. */
    public fun list(limit: Int = DEFAULT_LIMIT, cursor: String? = null, unreadOnly: Boolean = false): PusheeTask<PusheeInboxPage>

    /** Fetches the unread count from the server (and tells the unread count listeners). */
    public fun unreadCount(): PusheeTask<Int>

    /** Marks a message read. Idempotent: a read message keeps its first `readAt`. Completes with the message. */
    public fun markRead(messageId: String): PusheeTask<PusheeInboxMessage>

    /** Marks a message unread. Idempotent. Completes with the message. */
    public fun markUnread(messageId: String): PusheeTask<PusheeInboxMessage>

    public fun markAllRead(): PusheeTask<Unit>

    /** Deletes a message on every device of its owner. A message that is already gone counts as deleted. */
    public fun delete(messageId: String): PusheeTask<Unit>

    /** The last unread count the server answered, or null before the first inbox call. */
    public val currentUnreadCount: Int?

    /**
     * Observes the unread count: called with the current value (when known) and on every change,
     * on the main thread. While a listener is attached the count is refreshed when the app comes
     * to the foreground, when a Pushee push arrives and after a message is marked or deleted.
     */
    public fun addUnreadCountListener(listener: InboxUnreadCountListener): PusheeSubscription

    /** Fetches the unread count in the background for the listeners (coalesced, errors ignored). */
    public fun refreshUnreadCount()

    public companion object {
        /** Contract, `GET .../inbox`: `limit` 1 to 50, default 20. */
        public const val DEFAULT_LIMIT: Int = 20
        public const val MAX_LIMIT: Int = 50
    }
}

/** Argument checks and parsing of the inbox wire format (pure, unit-tested). */
internal object InboxWire {
    private const val MAX_ID_LENGTH = 64
    private const val MAX_CURSOR_LENGTH = 1024
    private val TIMESTAMP = Regex("""^(\d{4})-(\d{2})-(\d{2})[Tt ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|z|[+-]\d{2}:?\d{2})?$""")

    /** `?limit=..&cursor=..&unread=1`; throws `invalid_argument` for arguments the server would reject. */
    fun listQuery(limit: Int, cursor: String?, unreadOnly: Boolean): String {
        if (limit < 1 || limit > PusheeInbox.MAX_LIMIT) {
            throw PusheeException(PusheeErrorCode.INVALID_ARGUMENT, "limit must be a whole number from 1 to ${PusheeInbox.MAX_LIMIT}.")
        }
        if (cursor != null && (cursor.isEmpty() || cursor.length > MAX_CURSOR_LENGTH)) {
            throw PusheeException(PusheeErrorCode.INVALID_ARGUMENT, "cursor must be the nextCursor of the previous page.")
        }
        val query = StringBuilder("?limit=").append(limit)
        if (cursor != null) query.append("&cursor=").append(ApiClient.segment(cursor))
        if (unreadOnly) query.append("&unread=1")
        return query.toString()
    }

    /** The message id as a path segment; throws `invalid_argument` before any request is made. */
    fun messagePath(id: String): String {
        if (id.isEmpty() || id.length > MAX_ID_LENGTH) {
            throw PusheeException(PusheeErrorCode.INVALID_ARGUMENT, "The inbox message id must be 1 to 64 characters.")
        }
        return "/" + ApiClient.segment(id)
    }

    /** The wire message (snake_case) as a [PusheeInboxMessage]; null when it is not one. */
    fun parseMessage(raw: Any?): PusheeInboxMessage? {
        val m = raw as? Map<*, *> ?: return null
        val id = (m["id"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val title = m["title"] as? String ?: return null
        val createdAt = m["created_at"] as? String ?: return null
        val image = stringOrNull(m["image_url"])
        @Suppress("UNCHECKED_CAST")
        val data = (m["data"] as? Map<*, *>)?.let { map -> map.entries.associate { (k, v) -> k.toString() to v } }
        return PusheeInboxMessage(
            id = id,
            notificationId = m["notification"] as? String ?: "",
            title = title,
            body = stringOrNull(m["body"]),
            // The server only stores https URLs; checked again so an app never loads anything else.
            imageUrl = image?.takeIf { it.startsWith("https://", ignoreCase = true) },
            data = data,
            read = m["read"] == true,
            readAt = stringOrNull(m["read_at"]),
            createdAt = createdAt,
        )
    }

    /** `{"data": [...], "next_cursor": ..., "unread_count": n}`; entries that are not messages are skipped. */
    fun parsePage(body: Any?): PusheeInboxPage? {
        val b = body as? Map<*, *> ?: return null
        val list = b["data"] as? List<*> ?: return null
        val messages = list.mapNotNull { parseMessage(it) }
        return PusheeInboxPage(
            messages = messages,
            nextCursor = stringOrNull(b["next_cursor"]),
            unreadCount = parseUnreadCount(b) ?: messages.count { !it.read },
        )
    }

    /** `unread_count` of a list, unread-count or read-all answer. */
    fun parseUnreadCount(body: Any?): Int? {
        val n = (body as? Map<*, *>)?.get("unread_count") as? Number ?: return null
        val d = n.toDouble()
        return if (d >= 0 && d == Math.rint(d) && d <= Int.MAX_VALUE) d.toInt() else null
    }

    /** ISO 8601 (`2026-12-06T09:30:00+00:00`, `...Z`, fractional seconds) to epoch milliseconds. */
    fun parseTimestamp(value: String?): Long? {
        val match = TIMESTAMP.matchEntire(value?.trim() ?: return null) ?: return null
        val g = match.groupValues
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US)
        calendar.clear()
        calendar.isLenient = false
        return try {
            calendar.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
            val millis = if (g[7].isEmpty()) 0 else (g[7] + "00").substring(0, 3).toInt()
            calendar.set(Calendar.MILLISECOND, millis)
            var at = calendar.timeInMillis
            val zone = g[8]
            if (zone.isNotEmpty() && zone != "Z" && zone != "z") {
                val digits = zone.substring(1).replace(":", "")
                val offset = (digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()) * 60_000L
                at -= if (zone[0] == '+') offset else -offset
            }
            at
        } catch (e: IllegalArgumentException) {
            null // 2026-02-31 and friends
        }
    }

    /** Milliseconds since the epoch as the server writes timestamps (`2026-12-06T09:31:00+00:00`). */
    fun formatTimestamp(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+00:00'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))

    private fun stringOrNull(value: Any?): String? = (value as? String)?.takeIf { it.isNotEmpty() }
}
