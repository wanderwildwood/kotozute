package com.wanderwildwood.kotozute.feature.compose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which sends are held up until exact alarms are allowed. */
class NeedsExactAlarmTest {

    private val time = 1_900_000_000_000L

    @Test
    fun `the short send delay needs one`() {
        assertTrue(needsExactAlarm(delayMs = 3000, scheduledFor = 0L))
    }

    @Test
    fun `a scheduled message does not, with or without a send delay set`() {
        assertFalse(needsExactAlarm(delayMs = 0, scheduledFor = time))
        assertFalse(needsExactAlarm(delayMs = 3000, scheduledFor = time))
    }

    @Test
    fun `a plain send does not`() {
        assertFalse(needsExactAlarm(delayMs = 0, scheduledFor = 0L))
    }
}
