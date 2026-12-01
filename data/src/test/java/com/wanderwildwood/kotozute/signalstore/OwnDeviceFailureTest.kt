package com.wanderwildwood.kotozute.signalstore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Whose message would not open: one of this account's own devices, or somebody else.
 *
 * Upstream reads the sender from the protocol exception (`MessageDecryptor
 * .buildResultForDecryptionError`: `protocolException.sender`, `senderDevice`), because a
 * sealed-sender envelope carries no source of its own. Reading the envelope alone sent our own
 * devices' sealed messages down the path for other people, which refuses our own account --
 * so nothing was asked and nothing was repaired. Invented accounts only.
 */
class OwnDeviceFailureTest {

    private val self = "00000000-0000-4000-8000-00000000a0a0"
    private val ada = "00000000-0000-4000-8000-00000000ada1"

    @Test
    fun `a sealed message from our own device is ours, by the exception`() {
        assertEquals(3, SignalReceiver.ownDeviceOf(self, 3, null, null, self))
    }

    @Test
    fun `an identified one is ours too, the exception first`() {
        assertEquals(2, SignalReceiver.ownDeviceOf(self, 2, self, 2, self))
        assertEquals(1, SignalReceiver.ownDeviceOf(null, null, self, 1, self))
    }

    @Test
    fun `somebody else is not`() {
        assertNull(SignalReceiver.ownDeviceOf(ada, 1, null, null, self))
        assertNull(SignalReceiver.ownDeviceOf(null, null, ada, 1, self))
        // The exception's word beats the envelope's.
        assertNull(SignalReceiver.ownDeviceOf(ada, 1, self, 1, self))
    }

    @Test
    fun `no sender, no device, or no account says nothing`() {
        assertNull(SignalReceiver.ownDeviceOf(null, null, null, null, self))
        assertNull(SignalReceiver.ownDeviceOf("", 0, null, null, self))
        assertNull(SignalReceiver.ownDeviceOf(self, 0, null, null, self))
        assertNull(SignalReceiver.ownDeviceOf(self, 2, null, null, null))
    }
}
