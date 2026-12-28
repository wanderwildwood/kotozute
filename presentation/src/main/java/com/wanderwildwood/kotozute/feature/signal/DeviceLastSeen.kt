package com.wanderwildwood.kotozute.feature.signal

import android.content.Context
import android.text.format.DateFormat
import java.util.Date
import java.util.TimeZone

/**
 * The day a linked device was last seen, as a moment on that same day here.
 *
 * Signal's server gives only a day, as its midnight in UTC. West of Greenwich that moment is
 * still the evening before, so a device linked today read as yesterday. East of it, or late in
 * the evening here, the server's day may already be tomorrow: never later than [now].
 */
internal fun lastSeenHere(lastSeen: Long, now: Long, zone: TimeZone): Long =
    minOf(lastSeen - zone.getOffset(lastSeen), now)

internal fun lastSeenDay(context: Context, lastSeen: Long): String =
    DateFormat.getMediumDateFormat(context)
        .format(Date(lastSeenHere(lastSeen, System.currentTimeMillis(), TimeZone.getDefault())))
