package io.pushee.core

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min
import kotlin.math.pow

/** One HTTP exchange, as the transport sees it. */
public class HttpRequest(
    public val method: String,
    public val url: String,
    public val headers: Map<String, String>,
    public val body: String?,
)

/** Header names are lowercase. */
public class HttpResponse(
    public val status: Int,
    public val headers: Map<String, String>,
    public val body: String,
)

/** Sends one request. Throws [IOException] for network errors and timeouts. */
public fun interface HttpTransport {
    @Throws(IOException::class)
    public fun execute(request: HttpRequest): HttpResponse
}

/** `java.net.HttpURLConnection`: on the JVM and on Android, no dependency. */
public class UrlConnectionTransport(
    private val timeoutMillis: Int = REQUEST_TIMEOUT_MS,
) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body != null) {
                val bytes = request.body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream: InputStream? = if (status >= 400) connection.errorStream else connection.inputStream
            val body = stream?.use { readLimited(it) } ?: ""
            val headers = HashMap<String, String>()
            connection.headerFields.forEach { (name, values) ->
                if (name != null && values.isNotEmpty()) headers[name.lowercase()] = values.first()
            }
            return HttpResponse(status, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    /** Responses of the device API are tiny; a proxy's HTML error page is cut off. */
    private fun readLimited(stream: InputStream): String {
        val bytes = stream.readNBytesCompat(MAX_RESPONSE_BYTES)
        return String(bytes, Charsets.UTF_8)
    }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val n = read(buffer, 0, min(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    public companion object {
        public const val REQUEST_TIMEOUT_MS: Int = 15_000
        private const val MAX_RESPONSE_BYTES = 256 * 1024
    }
}

/** A device API call. `deviceSecret` is sent as `X-Pushee-Device-Secret` (identity, tags, events). */
public class ApiRequest(
    public val method: String,
    public val path: String,
    public val body: Any? = null,
    public val deviceSecret: String? = null,
    /** Extra headers, e.g. `If-None-Match` of the in-app messages fetch. */
    public val headers: Map<String, String> = emptyMap(),
)

/** What the SDK does with a response, following the contract's retry rules. */
public sealed class ApiOutcome {
    /** 2xx, and `304 Not Modified` (body `null`). [headers] are the response's, names lowercase. */
    public class Ok(
        public val status: Int,
        public val body: Any?,
        public val headers: Map<String, String> = emptyMap(),
    ) : ApiOutcome()

    /** Network error, timeout, 5xx or 429 (with its `Retry-After` in seconds when sent). */
    public class Retry(public val status: Int?, public val retryAfterSeconds: Long?) : ApiOutcome()

    public object Unauthenticated : ApiOutcome()

    /** 402 `subscriber_limit_reached`. */
    public class Limit(public val code: String) : ApiOutcome()

    /** 404, 422 and any other 4xx: never retried. */
    public class Fail(public val status: Int, public val fields: List<String>) : ApiOutcome()
}

/** Maps a status code to the contract's retry table. */
public fun classify(status: Int, body: Any?, retryAfter: String?): ApiOutcome {
    if (status in 200..299) return ApiOutcome.Ok(status, body)
    // Only conditional GETs (If-None-Match) get it: "nothing changed, keep your copy".
    if (status == 304) return ApiOutcome.Ok(status, null)
    if (status == 429) return ApiOutcome.Retry(status, parseRetryAfter(retryAfter))
    if (status >= 500) return ApiOutcome.Retry(status, null)
    if (status == 401) return ApiOutcome.Unauthenticated
    if (status == 402) return ApiOutcome.Limit(((body as? Map<*, *>)?.get("code") as? String) ?: "payment_required")
    val errors = (body as? Map<*, *>)?.get("errors") as? Map<*, *>
    return ApiOutcome.Fail(status, errors?.keys?.map { it.toString() } ?: emptyList())
}

/** `Retry-After` is an integer number of seconds (contract). Anything else is ignored. */
public fun parseRetryAfter(header: String?): Long? {
    val trimmed = header?.trim() ?: return null
    if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) return null
    return trimmed.toLongOrNull()
}

public object Backoff {
    public const val BASE_MS: Long = 1_000
    public const val CAP_MS: Long = 5 * 60_000

    /**
     * Exponential backoff with "equal jitter": attempt 0 waits 0.5-1 s, attempt 1 1-2 s, 2 2-4 s ...
     * capped at 5 minutes (contract, retry rules: "1 s, 2 s, 4 s ... capped at a few minutes").
     * [random] returns a value in [0, 1).
     */
    public fun delay(attempt: Int, random: () -> Double): Long {
        val exp = min(CAP_MS.toDouble(), BASE_MS * 2.0.pow(attempt.coerceIn(0, 30)))
        return Math.round(exp / 2 + random() * (exp / 2))
    }
}

/** Sends device API requests to https://pushee.io: app key, JSON headers, the retry classification. */
public class ApiClient(
    private val appKey: String,
    private val transport: HttpTransport,
) {
    private val base = "https://pushee.io"

    public fun send(request: ApiRequest): ApiOutcome {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        if (request.body != null) headers["Content-Type"] = "application/json"
        headers["X-Pushee-App-Key"] = appKey
        if (request.deviceSecret != null) headers["X-Pushee-Device-Secret"] = request.deviceSecret
        headers.putAll(request.headers)
        return try {
            val response = transport.execute(
                HttpRequest(request.method, base + request.path, headers, request.body?.let { Json.encode(it) }),
            )
            when (val outcome = classify(response.status, Json.parseOrNull(response.body), response.headers["retry-after"])) {
                is ApiOutcome.Ok -> ApiOutcome.Ok(outcome.status, outcome.body, response.headers)
                else -> outcome
            }
        } catch (e: IOException) {
            // Network error, timeout, TLS failure: retried with backoff. The exception is not logged:
            // platform messages can contain the URL and headers.
            ApiOutcome.Retry(null, null)
        } catch (e: RuntimeException) {
            // Some platform stacks throw unchecked exceptions for broken connections.
            ApiOutcome.Retry(null, null)
        }
    }

    public companion object {
        /** Percent-encodes one path segment (like JavaScript's encodeURIComponent). */
        public fun segment(value: String): String {
            val out = StringBuilder()
            for (b in value.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                if ((c in 'A'.code..'Z'.code) || (c in 'a'.code..'z'.code) || (c in '0'.code..'9'.code) || c.toChar() in "-_.~") {
                    out.append(c.toChar())
                } else {
                    out.append('%').append(String.format("%02X", c))
                }
            }
            return out.toString()
        }
    }
}
