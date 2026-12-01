package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.SelfReset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The split of messages that would not decrypt: our own other devices against other people,
 * and what was done about each. Invented accounts only.
 */
class UnreadLedgerTest {

    private var stored = ""
    private var clock = 1_000L
    private fun ledger() = UnreadLedger(load = { stored }, keep = { stored = it }, now = { clock })

    private val self = "00000000-0000-4000-8000-00000000a0a0"
    private val ada = "00000000-0000-4000-8000-00000000ada1"

    @Test
    fun `nothing yet reads as nothing`() {
        assertEquals(UnreadLedger.EMPTY, ledger().counts())
        assertFalse(ledger().counts().any)
        stored = "garbage"
        assertEquals(UnreadLedger.EMPTY, ledger().counts())
    }

    @Test
    fun `own devices and other people are counted apart, and survive a new ledger`() {
        ledger().failed(2, "ProtocolInvalidMessageException", retryReceiptSent = false)
        clock = 2_000L
        ledger().failed(null, "ProtocolNoSessionException", retryReceiptSent = true)
        ledger().failed(null, "ProtocolInvalidKeyIdException", retryReceiptSent = false)
        clock = 3_000L
        ledger().failed(3, "ProtocolInvalidMessageException", retryReceiptSent = false)

        val c = ledger().counts()
        assertEquals(2, c.ownNew)
        assertEquals(2, c.othersNew)
        assertEquals(3, c.lastOwnDevice)
        assertEquals("ProtocolInvalidMessageException", c.lastOwnReason)
        assertEquals(3_000L, c.lastOwnAt)
        assertEquals(1, c.receiptsSent)
        assertEquals(1, c.receiptsNotSent)
        assertEquals("ProtocolInvalidKeyIdException", c.lastOtherReason)
        assertEquals(2_000L, c.lastOtherAt)
        assertTrue(c.any)
    }

    @Test
    fun `a receipt flag on our own device is never counted as a receipt`() {
        ledger().failed(2, "ProtocolInvalidMessageException", retryReceiptSent = true)
        assertEquals(0, ledger().counts().receiptsSent)
        assertEquals(0, ledger().counts().receiptsNotSent)
    }

    @Test
    fun `the last reset is kept with its time`() {
        assertEquals(SelfReset.NONE, ledger().counts().reset)
        clock = 5_000L
        ledger().reset(SelfReset.FAILED)
        assertEquals(SelfReset.FAILED, ledger().counts().reset)
        clock = 6_000L
        ledger().reset(SelfReset.SENT)
        assertEquals(SelfReset.SENT, ledger().counts().reset)
        assertEquals(6_000L, ledger().counts().resetAt)
        // Nothing is not an ending, and does not wipe one.
        ledger().reset(SelfReset.NONE)
        assertEquals(SelfReset.SENT, ledger().counts().reset)
    }

    @Test
    fun `a reason cannot carry a separator, a newline or a number onto the screen`() {
        ledger().failed(2, "Bad|Thing\n42", retryReceiptSent = false)
        val c = ledger().counts()
        assertEquals("Bad Thing ##", c.lastOwnReason)
        assertEquals(2, c.lastOwnDevice)
    }

    @Test
    fun `clear starts again`() {
        ledger().failed(2, "ProtocolInvalidMessageException", retryReceiptSent = false)
        ledger().clear()
        assertEquals(UnreadLedger.EMPTY, ledger().counts())
    }

    @Test
    fun `a kept envelope is ours by its mark, its source, or an asked sender that is us`() {
        // Marked when its reset was queued: asked, no sender, a device.
        assertTrue(UnreadLedger.keptIsOwn(true, null, 2, null, self))
        // From before that: an identified envelope from our own account.
        assertTrue(UnreadLedger.keptIsOwn(false, null, 0, self, self))
        assertTrue(UnreadLedger.keptIsOwn(true, self, 2, null, self))
        // Somebody else, asked or not, sealed or not.
        assertFalse(UnreadLedger.keptIsOwn(true, ada, 1, null, self))
        assertFalse(UnreadLedger.keptIsOwn(false, null, 0, ada, self))
        assertFalse(UnreadLedger.keptIsOwn(false, null, 0, null, self))
        // Asked with no sender but no device either is not a mark.
        assertFalse(UnreadLedger.keptIsOwn(true, null, 0, null, self))
        // No account, no answer.
        assertFalse(UnreadLedger.keptIsOwn(true, null, 2, self, null))
    }
}
