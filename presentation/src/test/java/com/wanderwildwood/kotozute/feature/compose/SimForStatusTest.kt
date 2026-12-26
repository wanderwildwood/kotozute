package com.wanderwildwood.kotozute.feature.compose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Only a phone with more than one SIM ever shows this, so the rule is tested here. */
class SimForStatusTest {

    @Test
    fun `a tapped message names its SIM, counted from one`() {
        assertEquals(1, simForStatus(tapped = true, simCount = 2, simSlotIndex = 0))
        assertEquals(2, simForStatus(tapped = true, simCount = 2, simSlotIndex = 1))
    }

    @Test
    fun `a status line that shows by itself stays as it was`() {
        assertNull(simForStatus(tapped = false, simCount = 2, simSlotIndex = 1))
    }

    @Test
    fun `never named on a single-SIM phone`() {
        assertNull(simForStatus(tapped = true, simCount = 1, simSlotIndex = 0))
        assertNull(simForStatus(tapped = true, simCount = 0, simSlotIndex = null))
    }

    @Test
    fun `not named when the SIM is unknown or no longer in the phone`() {
        assertNull(simForStatus(tapped = true, simCount = 2, simSlotIndex = null))
        assertNull(simForStatus(tapped = true, simCount = 2, simSlotIndex = -1))
    }
}
