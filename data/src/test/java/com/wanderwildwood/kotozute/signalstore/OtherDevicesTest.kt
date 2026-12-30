package com.wanderwildwood.kotozute.signalstore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherDevicesTest {

    @Test
    fun `a linked computer counts`() {
        assertTrue(anyOtherDevice(listOf(1, 2), own = 1) { true })
    }

    @Test
    fun `a removed computer, whose session is put away, does not`() {
        assertFalse(anyOtherDevice(listOf(1, 2, 3), own = 1) { it == 1 })
    }

    @Test
    fun `one removed and one still linked counts`() {
        assertTrue(anyOtherDevice(listOf(2, 3), own = 1) { it == 3 })
    }

    @Test
    fun `this phone alone does not, whatever its own session says`() {
        assertFalse(anyOtherDevice(listOf(1), own = 1) { true })
        assertFalse(anyOtherDevice(emptyList(), own = 1) { true })
    }
}
