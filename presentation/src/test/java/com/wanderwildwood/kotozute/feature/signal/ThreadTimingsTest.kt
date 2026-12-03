package com.wanderwildwood.kotozute.feature.signal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadTimingsTest {

    @Test
    fun `opening is always said, other steps only when slow`() {
        assertTrue(ThreadTimings.worthSaying(ThreadTimings.Step.OPEN, 3))
        assertFalse(ThreadTimings.worthSaying(ThreadTimings.Step.CHANGE, 49))
        assertTrue(ThreadTimings.worthSaying(ThreadTimings.Step.CHANGE, 50))
        assertFalse(ThreadTimings.worthSaying(ThreadTimings.Step.CATCH_UP, 0))
        assertTrue(ThreadTimings.worthSaying(ThreadTimings.Step.CATCH_UP, 400))
    }

    @Test
    fun `the line holds only the step, a duration and a count`() {
        assertEquals(
            "MsgThreadTiming change=120ms messages=2140",
            ThreadTimings.line(ThreadTimings.Step.CHANGE, 120, 2140)
        )
        assertEquals(
            "MsgThreadTiming catchUp=0ms messages=0",
            ThreadTimings.line(ThreadTimings.Step.CATCH_UP, -5, -1)
        )
    }
}
