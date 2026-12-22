package com.wanderwildwood.kotozute.feature.compose

/**
 * Whether this send has to wait for "Alarms & reminders" to be allowed.
 *
 * Only the short send delay does: a hold of a few seconds on an inexact alarm could last many
 * minutes. A scheduled message goes without it, a little late at worst, because
 * `AlarmManagerImpl.setAlarm` falls back to an inexact alarm.
 */
internal fun needsExactAlarm(delayMs: Int, scheduledFor: Long): Boolean =
    delayMs != 0 && scheduledFor == 0L
