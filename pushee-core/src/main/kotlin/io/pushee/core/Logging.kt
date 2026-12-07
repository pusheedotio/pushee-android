package io.pushee.core

/** Log levels, from most to least verbose. [SILENT] turns the SDK's logging off. */
public enum class PusheeLogLevel { DEBUG, INFO, WARN, ERROR, SILENT }

/** Receives the SDK's log lines (Logcat on Android by default). */
public fun interface PusheeLogSink {
    public fun log(level: PusheeLogLevel, message: String)
}

/**
 * The logger only ever receives messages the SDK composed itself: status codes, error codes, field
 * names. Never pass the device secret, the push token, the app key, an identity hash or a server
 * response body into a message (contract, Storage rule 6).
 */
public class PusheeLogger(
    @Volatile public var level: PusheeLogLevel = PusheeLogLevel.WARN,
    private val sink: PusheeLogSink = PusheeLogSink { l, m -> System.err.println("[Pushee] $l $m") },
) {
    public fun debug(message: String): Unit = at(PusheeLogLevel.DEBUG, message)
    public fun info(message: String): Unit = at(PusheeLogLevel.INFO, message)
    public fun warn(message: String): Unit = at(PusheeLogLevel.WARN, message)
    public fun error(message: String): Unit = at(PusheeLogLevel.ERROR, message)

    private fun at(l: PusheeLogLevel, message: String) {
        if (l.ordinal >= level.ordinal && level != PusheeLogLevel.SILENT) sink.log(l, message)
    }
}
