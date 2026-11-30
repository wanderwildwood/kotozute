package com.wanderwildwood.kotozute.signalstore

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.api.messages.EnvelopeContentValidator
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.SyncMessage
import java.nio.ByteBuffer
import java.util.UUID

/**
 * What became of the copies of the account's own sends from its other devices.
 *
 * Every way a sent transcript can end without a row used to be silent in a release build, so a
 * copy that never appeared looked exactly like a copy that never came. Each exit is driven here
 * the way [SignalReceiver] drives it -- the normalizer's `ended` callback straight into the
 * ledger -- and the ledger must say which one it was.
 */
class SentCopyLedgerTest {

    private val selfUuid = UUID.fromString("0d0d0d0d-1e1e-4f2f-8a3a-4b4b4b4b4b4b")
    private val self = ServiceId.ACI.from(selfUuid)
    private val theirs = ServiceId.ACI.from(UUID.fromString("11111111-2222-4333-8444-555555555555"))
    private val at = 1789646040389L

    /** A transcript reaches this phone from device 1, identified, as this account. */
    private val fromPrimary = EnvelopeMetadata(self, null, 1, false, null, self, CiphertextMessage.WHISPER_TYPE)

    private var line = ""
    private val ledger = SentCopyLedger(load = { line }, keep = { line = it }, now = { 5_000L })

    private fun binary(id: UUID) = ByteBuffer.allocate(16)
        .putLong(id.mostSignificantBits)
        .putLong(id.leastSignificantBits)
        .array()
        .toByteString()

    private fun sent(
        message: DataMessage? = DataMessage(body = "See you at six, Tomas", timestamp = at),
        recipientUpdate: Boolean? = null,
        timestamp: Long? = at,
        destination: ServiceId? = theirs
    ) = Content(
        syncMessage = SyncMessage(
            sent = SyncMessage.Sent(
                destinationServiceIdBinary = destination?.toByteString(),
                timestamp = timestamp,
                message = message,
                isRecipientUpdate = recipientUpdate
            )
        )
    )

    /** What the receiver does with one transcript: counted seen, then exactly one ending. */
    private fun receive(content: Content, selfAci: String? = self.toString()): com.wanderwildwood.kotozute.signal.BridgeMessage? {
        ledger.record(SentCopyLedger.Outcome.SEEN)
        var ended = false
        val message = ContentNormalizer.normalize(
            content, fromPrimary, selfAci, null,
            ended = { reason, onPurpose ->
                ended = true
                ledger.record(
                    if (onPurpose) SentCopyLedger.Outcome.NOT_A_MESSAGE else SentCopyLedger.Outcome.REFUSED,
                    reason
                )
            }
        )
        if (message != null) ledger.record(SentCopyLedger.Outcome.FILED)
        else if (!ended) ledger.record(SentCopyLedger.Outcome.REFUSED, "nothing to store")
        return message
    }

    private fun assertRefused(reason: String) {
        val c = ledger.counts()
        assertEquals(1, c.seen)
        assertEquals(0, c.filed)
        assertEquals(1, c.refused)
        assertEquals(reason, c.lastReason)
        assertEquals(5_000L, c.lastAt)
    }

    private fun assertNotAMessage() {
        val c = ledger.counts()
        assertEquals(1, c.seen)
        assertEquals(0, c.filed)
        assertEquals(1, c.notMessages)
        assertEquals(0, c.refused)
        // On purpose is not a fault, and does not overwrite the last real reason.
        assertEquals("", c.lastReason)
    }

    // -- the normalizer's exits, one each ------------------------------------------------------

    @Test
    fun `a transcript with no message in it is not a message`() {
        assertNull(receive(sent(message = null)))
        assertNotAMessage()
    }

    @Test
    fun `a recipient update is not a message`() {
        assertNull(receive(sent(recipientUpdate = true)))
        assertNotAMessage()
    }

    @Test
    fun `a transcript with no conversation to file it in is refused and says so`() {
        // Nobody named, no group, and this phone does not know who it is yet.
        assertNull(receive(sent(destination = null), selfAci = null))
        assertRefused(ContentNormalizer.NO_THREAD)
    }

    @Test
    fun `a timer change is not a message`() {
        val timer = DataMessage(timestamp = at, flags = DataMessage.Flags.EXPIRATION_TIMER_UPDATE.value, expireTimer = 3600)
        assertNull(receive(sent(message = timer)))
        assertNotAMessage()
    }

    @Test
    fun `a profile key update is not a message`() {
        val key = DataMessage(timestamp = at, flags = DataMessage.Flags.PROFILE_KEY_UPDATE.value)
        assertNull(receive(sent(message = key)))
        assertNotAMessage()
    }

    @Test
    fun `a delete is not a message`() {
        val delete = DataMessage(timestamp = at, delete = DataMessage.Delete(targetSentTimestamp = at - 10))
        assertNull(receive(sent(message = delete)))
        assertNotAMessage()
    }

    @Test
    fun `an admin delete is not a message`() {
        val delete = DataMessage(
            timestamp = at,
            adminDelete = DataMessage.AdminDelete(targetAuthorAciBinary = theirs.toByteString(), targetSentTimestamp = at - 10)
        )
        assertNull(receive(sent(message = delete)))
        assertNotAMessage()
    }

    @Test
    fun `a transcript with no timestamp anywhere is refused and says so`() {
        assertNull(receive(sent(message = DataMessage(body = "Lunch?"), timestamp = null)))
        assertRefused(ContentNormalizer.NO_TIMESTAMP)
    }

    @Test
    fun `a transcript whose message has no timestamp is filed under the transcript's own`() {
        // Upstream files a sent transcript under `sent.timestamp` alone.
        val message = receive(sent(message = DataMessage(body = "Lunch?"), timestamp = at))
        assertNotNull(message)
        assertEquals(at, message!!.ts)
        assertEquals(1, ledger.counts().filed)
    }

    @Test
    fun `a reaction that is not one emoji is refused and says so`() {
        val reaction = DataMessage(
            timestamp = at,
            reaction = DataMessage.Reaction(emoji = "nice", targetAuthorAciBinary = theirs.toByteString(), targetSentTimestamp = at - 10)
        )
        assertNull(receive(sent(message = reaction)))
        assertRefused(ContentNormalizer.REACTION_NOT_ONE_EMOJI)
    }

    @Test
    fun `a pin is not a message`() {
        val pin = DataMessage(
            timestamp = at,
            pinMessage = DataMessage.PinMessage(targetAuthorAciBinary = theirs.toByteString(), targetSentTimestamp = at - 10, pinDurationForever = true)
        )
        assertNull(receive(sent(message = pin)))
        assertNotAMessage()
    }

    // -- what does get filed -------------------------------------------------------------------

    @Test
    fun `a transcript naming its recipient only in the binary field is filed in their conversation`() {
        val message = receive(sent())
        assertNotNull(message)
        assertEquals("direct:$theirs", message!!.threadKey)
        assertTrue(message.outgoing)
        assertEquals(1, ledger.counts().filed)
        assertEquals(0, ledger.counts().refused)
    }

    @Test
    fun `a note to self is filed in the note to self conversation`() {
        val message = receive(sent(destination = self, message = DataMessage(body = "Buy oat milk", timestamp = at)))
        assertNotNull(message)
        assertEquals("direct:$self", message!!.threadKey)
        assertTrue(message.outgoing)
        assertEquals(1, ledger.counts().filed)
    }

    // -- the receiver's own exits --------------------------------------------------------------

    @Test
    fun `a transcript the validator refuses keeps the validator's reason`() {
        // No destination, no group: Signal's own validator refuses it, and its reason is what
        // the receiver hands the ledger.
        val content = sent(destination = null)
        val result = EnvelopeContentValidator.validate(
            Envelope(sourceServiceId = selfUuid.toString(), sourceServiceIdBinary = binary(selfUuid), clientTimestamp = at),
            content, self, CiphertextMessage.WHISPER_TYPE
        )
        assertTrue(result is EnvelopeContentValidator.Result.Invalid)
        ledger.record(SentCopyLedger.Outcome.SEEN)
        ledger.record(SentCopyLedger.Outcome.REFUSED, (result as EnvelopeContentValidator.Result.Invalid).reason)
        assertTrue(ledger.counts().lastReason.startsWith("[SyncMessage] No valid destination!"))
        assertEquals(1, ledger.counts().refused)
    }

    @Test
    fun `a copy the store would not move counts as refused, not filed`() {
        ledger.record(SentCopyLedger.Outcome.SEEN)
        ledger.record(SentCopyLedger.Outcome.FILED)
        ledger.record(SentCopyLedger.Outcome.UNFILED, "already in another conversation")
        val c = ledger.counts()
        assertEquals(0, c.filed)
        assertEquals(1, c.refused)
        assertEquals("already in another conversation", c.lastReason)
    }

    @Test
    fun `a copy that threw is held, and a replay that files it adds to filed`() {
        ledger.record(SentCopyLedger.Outcome.SEEN)
        ledger.record(SentCopyLedger.Outcome.HELD, "threw: IllegalStateException")
        ledger.record(SentCopyLedger.Outcome.FILED)
        val c = ledger.counts()
        assertEquals(1, c.seen)
        assertEquals(1, c.held)
        assertEquals(1, c.filed)
        assertEquals("threw: IllegalStateException", c.lastReason)
    }

    // -- what is kept, and how ------------------------------------------------------------------

    @Test
    fun `the counts survive a restart`() {
        ledger.record(SentCopyLedger.Outcome.SEEN)
        ledger.record(SentCopyLedger.Outcome.REFUSED, "no timestamp")
        val again = SentCopyLedger(load = { line }, keep = { line = it })
        assertEquals(ledger.counts(), again.counts())
    }

    @Test
    fun `a reason cannot carry a number or break the line`() {
        ledger.record(SentCopyLedger.Outcome.REFUSED, "envelope: 1789646040389 | content\nnext")
        val reason = ledger.counts().lastReason
        assertFalse(reason.any { it.isDigit() })
        assertFalse(reason.contains('|'))
        assertFalse(reason.contains('\n'))
        // And it reads back whole.
        assertEquals(1, SentCopyLedger.decode(line).refused)
    }

    @Test
    fun `nothing kept, or something unreadable, reads as nothing yet`() {
        assertEquals(SentCopyLedger.EMPTY, SentCopyLedger.decode(""))
        assertEquals(SentCopyLedger.EMPTY, SentCopyLedger.decode("not a ledger"))
    }

    @Test
    fun `clearing starts again from nothing`() {
        ledger.record(SentCopyLedger.Outcome.SEEN)
        ledger.clear()
        assertEquals(0, ledger.counts().seen)
    }
}
