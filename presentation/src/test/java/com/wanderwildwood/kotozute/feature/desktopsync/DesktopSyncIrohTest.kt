package com.wanderwildwood.kotozute.feature.desktopsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopSyncIrohTest {

    @Test
    fun acceptsValid64CharHexEndpointId() {
        val valid = "0123456789abcdef".repeat(4)
        assertTrue(DesktopSyncIroh.isValidEndpointId(valid))
    }

    @Test
    fun rejectsMalformedEndpointIds() {
        assertFalse(DesktopSyncIroh.isValidEndpointId(null))
        assertFalse(DesktopSyncIroh.isValidEndpointId(""))
        assertFalse(DesktopSyncIroh.isValidEndpointId("ERR:bind failed"))
        assertFalse(DesktopSyncIroh.isValidEndpointId("0123456789abcdef".repeat(3)))
        assertFalse(DesktopSyncIroh.isValidEndpointId("0123456789ABCDEF".repeat(4)))
        assertFalse(DesktopSyncIroh.isValidEndpointId("z".repeat(64)))
    }

    @Test
    fun formatsLinkEntryWithIrohScheme() {
        val id = "a".repeat(64)
        assertEquals("Iroh" to "iroh://$id", DesktopSyncIroh.linkEntry(id))
    }
}
