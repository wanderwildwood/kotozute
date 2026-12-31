package com.wanderwildwood.kotozute.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which rows and addresses the Desktop Sync page shows. */
class DesktopSyncRowsTest {

    @Test
    fun `shown while Desktop Sync is on, paired or not`() {
        assertTrue(desktopSyncBrowserRowsShown(enabled = true, paired = 0))
        assertTrue(desktopSyncBrowserRowsShown(enabled = true, paired = 3))
    }

    @Test
    fun `shown while it is off if a browser is still paired`() {
        assertTrue(desktopSyncBrowserRowsShown(enabled = false, paired = 1))
        assertTrue(desktopSyncBrowserRowsShown(enabled = false, paired = 8))
    }

    @Test
    fun `hidden while it is off with nothing paired`() {
        assertFalse(desktopSyncBrowserRowsShown(enabled = false, paired = 0))
    }

    private val addresses = listOf("VPN" to "10.0.0.2", "Wi-Fi" to "192.168.1.20")

    @Test
    fun `VPN only leaves out what the server would refuse`() {
        assertEquals(listOf("VPN" to "10.0.0.2"), desktopSyncShownAddresses(addresses, true, setOf("VPN")))
        assertEquals(addresses, desktopSyncShownAddresses(addresses, false, setOf("VPN")))
    }
}
