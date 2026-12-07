package io.pushee.core

import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** The outcome of a [PusheeTask]. */
public sealed class PusheeResult<out T> {
    public data class Success<out T>(val value: T) : PusheeResult<T>()
    public data class Failure(val error: PusheeException) : PusheeResult<Nothing>()

    public fun getOrNull(): T? = (this as? Success<T>)?.value
    public fun errorOrNull(): PusheeException? = (this as? Failure)?.error
}

/** Java-friendly completion callback. */
public fun interface PusheeCallback<in T> {
    public fun onResult(result: PusheeResult<T>)
}

/**
 * The result of an SDK call that talks to the server. Completes once (success or failure).
 * Kotlin: `Pushee.setTags(...).await()`. Java: `.onComplete(result -> ...)`. Ignoring it is fine:
 * the call still runs, waits in the queue while offline and is retried by the SDK.
 */
public class PusheeTask<T> @InternalPusheeApi constructor(private val callbackExecutor: Executor) {
    private val lock = Any()
    private var result: PusheeResult<T>? = null
    private val listeners = ArrayList<Pair<Executor, PusheeCallback<T>>>()

    public val isComplete: Boolean get() = synchronized(lock) { result != null }

    /** Calls [callback] on the SDK's callback thread (the main thread on Android) once complete. */
    public fun onComplete(callback: PusheeCallback<T>): PusheeTask<T> = onComplete(callbackExecutor, callback)

    public fun onComplete(executor: Executor, callback: PusheeCallback<T>): PusheeTask<T> {
        val done = synchronized(lock) {
            result ?: run {
                listeners.add(executor to callback)
                null
            }
        }
        if (done != null) executor.execute { callback.onResult(done) }
        return this
    }

    /** Suspends until the task completes; throws [PusheeException] on failure. */
    public suspend fun await(): T = suspendCoroutine { cont ->
        onComplete(DirectExecutor) { r ->
            when (r) {
                is PusheeResult.Success -> cont.resume(r.value)
                is PusheeResult.Failure -> cont.resumeWithException(r.error)
            }
        }
    }

    @InternalPusheeApi
    public fun succeed(value: T): Unit = complete(PusheeResult.Success(value))

    @InternalPusheeApi
    public fun fail(error: PusheeException): Unit = complete(PusheeResult.Failure(error))

    private fun complete(r: PusheeResult<T>) {
        val pending = synchronized(lock) {
            if (result != null) return
            result = r
            ArrayList(listeners).also { listeners.clear() }
        }
        for ((executor, callback) in pending) executor.execute { callback.onResult(r) }
    }

    public companion object {
        /** A task that already failed (argument validation, missing init). */
        @OptIn(InternalPusheeApi::class)
        public fun <T> failed(error: PusheeException, executor: Executor = DirectExecutor): PusheeTask<T> =
            PusheeTask<T>(executor).also { it.fail(error) }
    }
}

/** Runs callbacks on the completing thread. */
public object DirectExecutor : Executor {
    override fun execute(command: Runnable): Unit = command.run()
}
