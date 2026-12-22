package com.wanderwildwood.kotozute.interactor

import io.reactivex.Flowable
import java.util.Collections

/**
 * Scheduled messages being sent by this process at this moment, by row id.
 *
 * A due message can be sent from three places: its alarm, the catch-up in
 * [UpdateScheduledMessageAlarms] (which also runs at the start of the process the alarm has
 * just woken), and Send now. A send can take many seconds and its row stays on the schedule
 * until it is over, so two of them can meet over one row.
 *
 * ⚠ Nothing is remembered once a send ends, whichever way it ends. Ids are used again (the
 * highest plus one), and Desktop Sync schedules on whole minutes, so a later message can have
 * both the id and the time of one that has gone: a claim kept after the send would leave it
 * unsent without a word. What stops a second send afterwards is the row itself. So the send
 * must read the row inside [once], and must have deleted it before it completes.
 */
object ScheduledSends {

    private val sending: MutableSet<Long> = Collections.synchronizedSet(HashSet())

    /** What [send] makes, or nothing at all if this row is already being sent. */
    fun once(id: Long, send: () -> Flowable<*>): Flowable<*> = Flowable.defer {
        if (sending.add(id)) send().doFinally { sending.remove(id) } else Flowable.empty<Any>()
    }
}
