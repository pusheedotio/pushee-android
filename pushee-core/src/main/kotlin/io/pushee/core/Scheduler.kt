package io.pushee.core

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** A handle to a delayed task. */
public fun interface Cancellable {
    public fun cancel()
}

/**
 * Runs the engine's work on ONE thread, one task at a time: all engine state is confined to it,
 * and network calls block it (never the caller's thread). Tests use a manual, virtual-time one.
 */
public interface PusheeScheduler {
    public fun execute(task: () -> Unit)

    public fun schedule(delayMillis: Long, task: () -> Unit): Cancellable

    /** Wall clock in milliseconds since the epoch (stored timestamps survive restarts). */
    public fun now(): Long
}

/** The production scheduler: a single daemon thread named `pushee`. */
public class ThreadScheduler(private val logger: PusheeLogger? = null) : PusheeScheduler {
    private val executor = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
        Thread(r, "pushee").apply { isDaemon = true }
    }).apply { removeOnCancelPolicy = true }

    override fun execute(task: () -> Unit) {
        executor.execute { guarded(task) }
    }

    override fun schedule(delayMillis: Long, task: () -> Unit): Cancellable {
        val future = executor.schedule({ guarded(task) }, delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        return Cancellable { future.cancel(false) }
    }

    override fun now(): Long = System.currentTimeMillis()

    private fun guarded(task: () -> Unit) {
        try {
            task()
        } catch (e: Throwable) {
            // A bug in the SDK must not take the thread (and with it every later call) down.
            logger?.error("Internal error (${e::class.java.simpleName}); the SDK keeps running.")
        }
    }
}
