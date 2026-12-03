package com.wanderwildwood.kotozute.feature.signal

/**
 * How long an open Signal conversation spends on the main thread, one log line per step that
 * took long enough to be felt.
 *
 * A measurement, not a feature, in the manner of `SendTimings`: a long conversation was
 * reported slow again, and a release build drops every Timber line, so nothing on the phone
 * said which step was slow. Always compiled, out through `android.util.Log` under [TAG]:
 *
 *     adb logcat -s MsgThreadTiming
 *
 * ⛔ **The line carries no content, no names, no numbers and no ids.** Only the step's name
 * from [Step], a duration in milliseconds and the count of messages in the conversation.
 */
object ThreadTimings {

    const val TAG = "MsgThreadTiming"

    /** Anything shorter is not worth a line, except [Step.OPEN], which is always said. */
    const val SLOW_MS = 50L

    enum class Step(val label: String) {
        /** From the screen being created to the conversation's first rows being known. */
        OPEN("open"),
        /** One pass of the conversation's change listener: rows, pins, notices, read. */
        CHANGE("change"),
        /** Catching the screen's Realm up after a send settled or a receipt came. */
        CATCH_UP("catchUp")
    }

    /** Whether a step that took [ms] gets a line. */
    fun worthSaying(step: Step, ms: Long): Boolean = step == Step.OPEN || ms >= SLOW_MS

    /** The line itself: `MsgThreadTiming change=120ms messages=2140`. */
    fun line(step: Step, ms: Long, messages: Int): String =
        "$TAG ${step.label}=${ms.coerceAtLeast(0)}ms messages=${messages.coerceAtLeast(0)}"

    /** Says it, when it is worth saying. Never throws: a measurement must not break a screen. */
    fun report(step: Step, ms: Long, messages: Int) {
        if (!worthSaying(step, ms)) return
        runCatching { android.util.Log.i(TAG, line(step, ms, messages)) }
    }
}
