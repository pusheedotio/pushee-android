package io.pushee.core

import java.io.File
import java.io.IOException
import java.util.PriorityQueue

const val ANDROID_TOKEN = "fcm-token-example:APA91bH-example_registration.token"
const val APP_KEY = "pk_test_app_key_0123456789"
const val BASE_URL = "https://pushee.io"
const val SUBSCRIBER = "01jc5x3k9m2v7n4q8r6t0y1zab"
const val DEVICE_ID = "8c1d4e7a-2b3f-4a60-9d51-0e6f7a8b9c10"

/** Virtual time: nothing runs until the test says so. */
class ManualScheduler(var time: Long = 1_700_000_000_000L) : PusheeScheduler {
    private class Item(val at: Long, val seq: Long, val task: () -> Unit) {
        var cancelled = false
    }

    private val items = PriorityQueue<Item>(compareBy<Item>({ it.at }, { it.seq }))
    private var seq = 0L

    override fun execute(task: () -> Unit) {
        items.add(Item(time, seq++, task))
    }

    override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable {
        val item = Item(time + delayMillis, seq++, task)
        items.add(item)
        return Cancellable { item.cancelled = true }
    }

    override fun now(): Long = time

    fun runUntilIdle() {
        while (true) {
            val next = items.peek() ?: return
            if (next.at > time) return
            items.poll()
            if (!next.cancelled) next.task()
        }
    }

    /** Moves the clock forward, running every timer that falls due on the way. */
    fun advance(millis: Long) {
        val target = time + millis
        while (true) {
            val next = items.peek()
            if (next == null || next.at > target) break
            items.poll()
            time = maxOf(time, next.at)
            if (!next.cancelled) next.task()
        }
        time = target
        runUntilIdle()
    }

    fun pendingTimers(): Int = items.count { !it.cancelled && it.at > time }
}

class Recorded(val method: String, val url: String, val path: String, val headers: Map<String, String>, val body: Any?)

/** A device API with the server's default answers; tests script exceptions with [once]. */
class FakeServer : HttpTransport {
    val requests = ArrayList<Recorded>()
    var subscriberId = SUBSCRIBER
    var identity = mapOf("required" to false, "verified" to false)

    /** The in-app messages list (`{"messages": [...]}` items) and its ETag; a matching If-None-Match answers 304. */
    var inAppMessages: List<Any?> = emptyList()
    var inAppEtag = "\"v1\""
    private val tags = sortedMapOf<String, String>()
    private val scripted = ArrayList<Pair<Regex, (Recorded) -> HttpResponse>>()

    fun once(path: String, status: Int, body: Any? = null, headers: Map<String, String> = emptyMap()) {
        scripted.add(Regex(path) to { _ -> HttpResponse(status, headers, if (body == null) "" else Json.encode(body)) })
    }

    fun onceNetworkError(path: String) {
        scripted.add(Regex(path) to { _ -> throw IOException("offline") })
    }

    /** Every request to [path] fails with a network error until [online] is called. */
    var offline = false

    fun of(path: String): List<Recorded> = requests.filter { Regex(path).containsMatchIn(it.path) }

    override fun execute(request: HttpRequest): HttpResponse {
        val path = request.url.removePrefix(BASE_URL)
        val recorded = Recorded(request.method, request.url, path, request.headers, request.body?.let { Json.parse(it) })
        requests.add(recorded)
        if (offline) throw IOException("offline")
        val index = scripted.indexOfFirst { it.first.containsMatchIn(path) }
        if (index >= 0) return scripted.removeAt(index).second(recorded)
        return default(recorded)
    }

    @Suppress("UNCHECKED_CAST")
    private fun default(r: Recorded): HttpResponse {
        val body = r.body as? Map<String, Any?> ?: emptyMap()
        return when {
            r.path == "/api/v1/sdk/devices" -> json(201, mapOf("id" to subscriberId, "identity" to identity))
            r.path.endsWith("/identity") -> json(
                200,
                mapOf("id" to subscriberId, "external_id" to body["external_id"], "identity_verified" to (body["identity_hash"] != null)),
            )
            r.path.endsWith("/tags") -> {
                (body["tags"] as Map<String, Any?>).forEach { (k, v) ->
                    val s = v?.toString()?.trim()
                    if (s.isNullOrEmpty()) tags.remove(k) else tags[k] = if (v is Double && v == Math.rint(v)) v.toLong().toString() else s
                }
                json(200, mapOf("tags" to tags))
            }
            r.path == "/api/v1/sdk/events" -> HttpResponse(204, emptyMap(), "")
            r.path.contains("/in-app-messages/") && r.path.endsWith("/events") -> HttpResponse(204, emptyMap(), "")
            r.path.contains("/in-app-messages") && r.method == "GET" ->
                if (r.headers["If-None-Match"] == inAppEtag) HttpResponse(304, mapOf("etag" to inAppEtag), "")
                else HttpResponse(200, mapOf("etag" to inAppEtag), Json.encode(mapOf("messages" to inAppMessages)))
            r.path.endsWith("/events") -> json(200, mapOf("accepted" to (body["events"] as List<*>).size))
            else -> json(404, mapOf("message" to "Not found."))
        }
    }

    private fun json(status: Int, body: Any?) = HttpResponse(status, emptyMap(), Json.encode(body))
}

class FakePlatform : PusheePlatform {
    var device = DeviceInfo("com.acme.app", "Europe/Berlin", "de-DE", "DE")
    var permitted = true
    var token: String? = ANDROID_TOKEN
    var nextTokenAfterDelete: String? = null
    var deletedTokens = 0

    override fun deviceInfo() = device
    override fun notificationsPermitted() = permitted
    override fun fetchPushToken(callback: (String?) -> Unit) = callback(token)
    override fun deletePushToken(callback: () -> Unit) {
        deletedTokens++
        token = nextTokenAfterDelete
        callback()
    }
}

/** A store whose reads or writes fail, like a broken Keystore. */
class BrokenStore(private val failReads: Boolean) : SecureStore {
    override fun get(key: String): String? = if (failReads) throw StorageException("read") else null
    override fun set(key: String, value: String): Unit = throw StorageException("write")
    override fun delete(key: String) {}
}

class Rig(
    val store: SecureStore = InMemoryStore(),
    val server: FakeServer = FakeServer(),
    val platform: FakePlatform = FakePlatform(),
    val scheduler: ManualScheduler = ManualScheduler(),
    consentRequired: Boolean = false,
    identityHashProvider: IdentityHashProvider? = null,
    deviceId: String = DEVICE_ID,
) {
    val logs = ArrayList<Pair<PusheeLogLevel, String>>()
    val engine = PusheeEngine(
        EngineConfig(APP_KEY, consentRequired = consentRequired, identityHashProvider = identityHashProvider),
        platform,
        store,
        server,
        scheduler,
        DirectExecutor,
        PusheeLogger(PusheeLogLevel.DEBUG) { level, message -> logs.add(level to message) },
        random = { 0.0 },
        randomUUID = { deviceId },
    )

    fun start(): Rig {
        engine.start()
        settle()
        return this
    }

    fun settle() = scheduler.runUntilIdle()

    fun secret(): String = (store as InMemoryStore).items[StoreKeys.DEVICE_SECRET]!!

    /** The result of a task after letting the engine run. */
    fun <T> resultOf(task: PusheeTask<T>): PusheeResult<T>? {
        settle()
        var result: PusheeResult<T>? = null
        task.onComplete(DirectExecutor) { result = it }
        return result
    }

    /** Another launch of the app: same storage, server and clock. */
    fun relaunch(configure: (Rig) -> Unit = {}): Rig =
        Rig(store, server, platform, scheduler).also(configure)
}

// ---- the contract fixture (copy of docs/sdk-contract.md's example blocks) ----

class Exchange(val method: String, val path: String, val modifiers: List<String>, val request: Any?, val status: Int, val response: Any?)

object Contract {
    val fixtureFile: File = File(System.getProperty("pushee.fixture") ?: "src/test/resources/contract-examples.json")

    val fixture: Map<String, Any?> by lazy {
        @Suppress("UNCHECKED_CAST")
        Json.parse(fixtureFile.readText()) as Map<String, Any?>
    }

    val exchanges: List<Exchange> by lazy {
        (fixture["exchanges"] as List<*>).map { e ->
            val m = e as Map<*, *>
            Exchange(
                m["method"] as String,
                m["path"] as String,
                (m["modifiers"] as List<*>).map { it.toString() },
                m["request"],
                (m["status"] as Number).toInt(),
                m["response"],
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    val examples: Map<String, Any?> get() = fixture["examples"] as Map<String, Any?>

    fun find(method: String, pathPrefix: String, status: Int, predicate: (Exchange) -> Boolean = { true }): Exchange =
        exchanges.firstOrNull { it.method == method && it.path.startsWith(pathPrefix) && it.status == status && predicate(it) }
            ?: error("No contract example for $method $pathPrefix $status")

    /** Same block syntax the server's ContractExamplesTest and the Expo SDK's parser read. */
    fun parse(markdown: String): Map<String, Any?> {
        val blocks = Regex("```(json|text) (request|response|example) ?([^\\n]*)\\n([\\s\\S]*?)```").findAll(markdown)
        val exchanges = ArrayList<Map<String, Any?>>()
        val examples = LinkedHashMap<String, Any?>()
        var pending: Map<String, Any?>? = null
        for (block in blocks) {
            val (lang, kind, header, content) = block.destructured
            val body = if (lang == "json" && content.trim().isNotEmpty()) Json.parse(content) else null
            val words = header.trim().split(Regex("\\s+"))
            when {
                kind == "example" -> examples[words[0]] = body
                kind == "request" -> pending = linkedMapOf(
                    "method" to words[0],
                    "path" to words[1],
                    "modifiers" to words.drop(2),
                    "request" to body,
                )
                pending != null -> {
                    exchanges.add(LinkedHashMap(pending).apply { put("status", words[0].toLong()); put("response", body) })
                    pending = null
                }
            }
        }
        return linkedMapOf("exchanges" to exchanges, "examples" to examples)
    }
}

/** Replaces `{{placeholders}}` the way the server's contract test does. */
fun fill(value: Any?, vars: Map<String, String>): Any? =
    Json.parse(Json.encode(value).replace(Regex("\\{\\{(\\w+)\\}\\}")) { m -> vars[m.groupValues[1]] ?: m.value })

/** Every key of [expected] is in [actual] with an equal value (like Jest's toMatchObject, one level). */
fun assertSubset(expected: Map<*, *>, actual: Map<*, *>) {
    for ((k, v) in expected) {
        org.junit.Assert.assertEquals("field $k", v, actual[k])
    }
}
