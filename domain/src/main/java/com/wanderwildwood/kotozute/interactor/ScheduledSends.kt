package com.wanderwildwood.kotozute.interactor

import java.util.Collections

/**
 * Scheduled messages being sent, or already sent, by this process.
 *
 * A message whose time has passed can be sent from two places: its alarm, and the catch-up in
 * [UpdateScheduledMessageAlarms]. Without exact alarms the alarm can come up to an hour after
 * the time, so the two can meet, and the row stays on the schedule until the send is over. The
 * first to claim it sends it; the other does nothing.
 *
 * A claim is kept once the message has gone, since its row is deleted a moment later, and
 * released if it has not, so it can be tried again. Keyed by [ScheduledSignalResult.key], id
 * and time together: ids are used again, and a later message must not find its id taken.
 */
object ScheduledSends {

    private val claimed: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** True for the one caller that may send it. */
    fun claim(key: String): Boolean = claimed.add(key)

    fun release(key: String) {
        claimed.remove(key)
    }
}
