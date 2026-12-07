package io.pushee.core

import java.math.BigDecimal

/** What this device remembers about one message (the server's state is combined with it). */
@InternalPusheeApi
public data class InAppMessageState(
    val shownCount: Int = 0,
    /** Epoch milliseconds. */
    val lastShownAt: Long? = null,
    /** The session number of the last impression (for `every_session`). */
    val lastSession: Int? = null,
)

/**
 * The evaluation point that runs the evaluation. `session_start` and `event` conditions hold only
 * during the evaluation they cause.
 */
@InternalPusheeApi
public sealed class InAppMoment {
    public object None : InAppMoment()
    public object SessionStart : InAppMoment()
    public data class Event(val name: String) : InAppMoment()
}

/** Everything an evaluation looks at, besides the messages. */
@InternalPusheeApi
public data class InAppEvaluationContext(
    val now: Long,
    val moment: InAppMoment,
    /** `null` before the first session of the process. */
    val sessionStartedAt: Long?,
    val session: Int,
    val triggers: Map<String, Any>,
    val states: Map<String, InAppMessageState>,
)

/** The client algorithm of docs/in-app-messages.md, without side effects. */
@InternalPusheeApi
public object InAppEvaluator {
    /** The message to show now: eligible ones, highest `priority` first, ties by the smallest `id`. */
    public fun select(messages: List<InAppMessage>, context: InAppEvaluationContext): InAppMessage? =
        messages.filter { isEligible(it, context) }
            .minWithOrNull(compareByDescending<InAppMessage> { it.priority }.thenBy { it.id })

    public fun isEligible(message: InAppMessage, context: InAppEvaluationContext): Boolean {
        if (message.startsAt != null && context.now < message.startsAt) return false
        if (message.endsAt != null && context.now >= message.endsAt) return false
        if (!message.triggers.all { holds(it, context) }) return false
        return frequencyAllows(message, context.states[message.id], context.session, context.now)
    }

    public fun holds(condition: InAppCondition, context: InAppEvaluationContext): Boolean = when (condition) {
        is InAppCondition.SessionStart -> context.moment == InAppMoment.SessionStart
        is InAppCondition.Event -> context.moment == InAppMoment.Event(condition.name)
        is InAppCondition.Trigger -> compare(context.triggers[condition.key], condition.op, condition.value)
        is InAppCondition.SessionTime -> {
            val started = context.sessionStartedAt
            started != null && context.now - started >= condition.seconds * 1000L
        }
    }

    /** Uses `max(local, server)` of the shown count and the later of the two last-shown times. */
    public fun frequencyAllows(message: InAppMessage, state: InAppMessageState?, session: Int, now: Long): Boolean {
        val shownCount = maxOf(state?.shownCount ?: 0, message.serverShownCount)
        val lastShown = listOfNotNull(state?.lastShownAt, message.serverLastShownAt).maxOrNull()
        val frequency = message.frequency
        val maxTimes = frequency.maxTimes
        return when (frequency.kind) {
            InAppFrequency.Kind.ONCE -> shownCount == 0
            InAppFrequency.Kind.EVERY_SESSION -> {
                if (maxTimes != null && shownCount >= maxTimes) false else state?.lastSession != session
            }
            InAppFrequency.Kind.INTERVAL -> {
                val hours = frequency.hours
                when {
                    maxTimes != null && shownCount >= maxTimes -> false
                    lastShown == null || hours == null -> true
                    else -> now - lastShown >= hours * 3_600_000L
                }
            }
        }
    }

    // ---- trigger comparison ----

    /**
     * `eq` / `neq` compare strings (numbers in their shortest decimal form, booleans `true` /
     * `false`); `gt` / `lt` compare numbers (numeric strings count, anything else never matches);
     * `neq` also holds for an unset key, `exists` for a set one.
     */
    public fun compare(actual: Any?, op: InAppTriggerOp, expected: Any?): Boolean = when (op) {
        InAppTriggerOp.EXISTS -> actual != null
        InAppTriggerOp.EQ -> actual != null && expected != null && string(actual) == string(expected)
        InAppTriggerOp.NEQ -> actual == null || expected == null || string(actual) != string(expected)
        InAppTriggerOp.GT, InAppTriggerOp.LT -> {
            val a = actual?.let(::number)
            val b = expected?.let(::number)
            if (a == null || b == null) false else if (op == InAppTriggerOp.GT) a > b else a < b
        }
    }

    public fun string(value: Any): String = when (value) {
        is String -> value
        is Boolean -> if (value) "true" else "false"
        is Long, is Int, is Short, is Byte -> value.toString()
        is Number -> decimal(value.toDouble())
        else -> value.toString()
    }

    private val NUMERIC = Regex("^-?[0-9]+(\\.[0-9]+)?$")

    public fun number(value: Any): Double? = when (value) {
        is Boolean -> null
        is Number -> value.toDouble().takeIf { it.isFinite() }
        is String -> if (NUMERIC.matches(value)) value.toDoubleOrNull() else null
        else -> null
    }

    /** The shortest decimal form: `7.0` is `7`, `7.5` stays `7.5`. */
    public fun decimal(value: Double): String {
        if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) return value.toLong().toString()
        if (!value.isFinite()) return value.toString()
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }
}
