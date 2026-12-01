package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.model.SignalMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The value a conversation compares to decide whether a row's status line has to be drawn
 * again. A send keeps its id, body and date from "Sending…" to read, so every step of the way
 * has to come out different here, or the row is left saying what it said before.
 */
class SignalRowStatusTest {

    private fun ours(
        state: Int = SignalMessage.SEND_SENT,
        failure: String = "",
        delivered: Long = 0,
        read: Long = 0,
        viewed: Long = 0,
        revision: Long = 0,
    ) = SignalRowStatus.of(true, state, failure, delivered, read, viewed, revision)

    @Test
    fun sendingAndSentDiffer() {
        assertNotEquals(ours(state = SignalMessage.SEND_SENDING), ours(state = SignalMessage.SEND_SENT))
    }

    @Test
    fun sendingAndNotSentDiffer() {
        assertNotEquals(ours(state = SignalMessage.SEND_SENDING), ours(state = SignalMessage.SEND_FAILED))
    }

    @Test
    fun aNewReasonForNotSendingDiffers() {
        assertNotEquals(
            ours(state = SignalMessage.SEND_FAILED, failure = "a"),
            ours(state = SignalMessage.SEND_FAILED, failure = "b"),
        )
    }

    @Test
    fun eachReceiptDiffers() {
        val sent = ours()
        val delivered = ours(delivered = 1)
        val read = ours(delivered = 1, read = 2)
        val opened = ours(delivered = 1, read = 2, viewed = 3)
        assertNotEquals(sent, delivered)
        assertNotEquals(delivered, read)
        assertNotEquals(read, opened)
    }

    @Test
    fun anEditDiffers() {
        assertNotEquals(ours(), ours(revision = 5))
    }

    @Test
    fun theSameStateIsEqualWhateverTheTimes() {
        // Only whether a receipt has come is drawn, not when: a second receipt for the same
        // step is no reason to redraw.
        assertEquals(ours(delivered = 1, read = 2), ours(delivered = 10, read = 20))
    }

    @Test
    fun anIncomingMessageShowsNoSendStateOrReceipts() {
        // Nothing on the row speaks of these for a message someone else sent.
        assertEquals(
            SignalRowStatus.of(false, SignalMessage.SEND_SENT, "", 0, 0, 0, 0),
            SignalRowStatus.of(false, SignalMessage.SEND_SENDING, "x", 1, 2, 3, 0),
        )
    }

    @Test
    fun aReasonLeftOnASentMessageIsIgnored() {
        assertEquals(ours(), ours(failure = "stale"))
    }
}
