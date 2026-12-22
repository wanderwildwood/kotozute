package com.wanderwildwood.kotozute.interactor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The alarm and the catch-up can both reach a due message; only one of them may send it. */
class ScheduledSendsTest {

    private val time = 1_900_000_000_000L

    @Test
    fun `only the first claim sends`() {
        val key = ScheduledSignalResult.key(41, time)
        assertTrue(ScheduledSends.claim(key))
        assertFalse(ScheduledSends.claim(key))
    }

    @Test
    fun `a message that did not go can be claimed again`() {
        val key = ScheduledSignalResult.key(42, time)
        assertTrue(ScheduledSends.claim(key))
        ScheduledSends.release(key)
        assertTrue(ScheduledSends.claim(key))
    }

    @Test
    fun `a later message given the same id is not held back`() {
        assertTrue(ScheduledSends.claim(ScheduledSignalResult.key(43, time)))
        assertTrue(ScheduledSends.claim(ScheduledSignalResult.key(43, time + 60_000)))
    }
}
