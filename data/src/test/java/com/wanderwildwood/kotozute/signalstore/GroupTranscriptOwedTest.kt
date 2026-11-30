package com.wanderwildwood.kotozute.signalstore

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.messages.SendMessageResult
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.api.push.exceptions.RateLimitException
import org.whispersystems.signalservice.internal.push.AttachmentPointer
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import java.util.Optional
import java.util.UUID

/**
 * A group send that reached its members and then had its transcript refused.
 *
 * The library sends to the members, then the copy for this account's other devices. When that
 * second step was rate limited, the whole send threw and read as "Nothing was sent" -- while
 * the members had it -- and "send again" sent them a second copy. Here a fake send does exactly
 * that, and the send must come out as sent, with a transcript owed and sent later under the
 * message's original timestamp.
 */
class GroupTranscriptOwedTest {

    private val ada = ServiceId.ACI.from(UUID.fromString("11111111-2222-4333-8444-555555555555"))
    private val tomas = ServiceId.ACI.from(UUID.fromString("22222222-3333-4444-8555-666666666666"))
    private val at = 1789646040389L

    private val sentContent = Content(dataMessage = DataMessage(body = "Dinner at seven?", timestamp = at))

    private fun reached(who: ServiceId) = SendMessageResult.success(
        SignalServiceAddress(who), listOf(1), true, false, 10, Optional.of(sentContent)
    )

    private val rateLimited = RateLimitException(413, "Rate limit exceeded", Optional.of(90_000L))

    @Test
    fun `members reached, then the transcript refused, is a sent message`() {
        val outcome = GroupSendGuard.run { delivery ->
            // As the library does it: each member completes, the members are done, and then
            // the transcript to this account's other devices is refused.
            delivery.onPartialSendComplete(reached(ada))
            delivery.onPartialSendComplete(reached(tomas))
            delivery.onMessageSent()
            throw rateLimited
        }
        assertTrue(outcome is GroupSendGuard.Outcome.ReachedThenThrew)
        outcome as GroupSendGuard.Outcome.ReachedThenThrew
        assertEquals(2, outcome.reached.size)
        assertTrue(outcome.membersDone)
        assertTrue(SignalSender.isRateLimit(outcome.failure))
        assertEquals(90_000L, SignalSender.retryAfterOf(outcome.failure))
    }

    @Test
    fun `a member's own failure thrown after others had it is still a sent message`() {
        val outcome = GroupSendGuard.run { delivery ->
            delivery.onPartialSendComplete(reached(ada))
            throw rateLimited
        }
        assertTrue(outcome is GroupSendGuard.Outcome.ReachedThenThrew)
        assertFalse((outcome as GroupSendGuard.Outcome.ReachedThenThrew).membersDone)
    }

    @Test
    fun `a throw before anybody had it is not sent`() {
        val outcome = GroupSendGuard.run { delivery ->
            delivery.onPartialSendComplete(SendMessageResult.rateLimitFailure(SignalServiceAddress(ada), rateLimited))
            throw rateLimited
        }
        assertTrue(outcome is GroupSendGuard.Outcome.Threw)
    }

    @Test
    fun `a send that returns is finished, whatever its results`() {
        val outcome = GroupSendGuard.run { listOf(reached(ada)) }
        assertTrue(outcome is GroupSendGuard.Outcome.Finished)
    }

    @Test
    fun `the owed transcript is the library's, under the original timestamp`() {
        val padding = byteArrayOf(1, 2, 3).toByteString()
        val transcript = OwedTranscripts.transcriptOf(
            sentContent, at, listOf(ada.toByteString() to null, tomas.toByteString() to null), at + 5, padding
        )
        assertNotNull(transcript)
        val sent = transcript!!.syncMessage!!.sent!!
        assertEquals(at, sent.timestamp)
        assertEquals(sentContent.dataMessage, sent.message)
        assertEquals(false, sent.isRecipientUpdate)
        assertEquals(listOf(ada.toByteString(), tomas.toByteString()), sent.unidentifiedStatus.map { it.destinationServiceIdBinary })
        assertTrue(sent.unidentifiedStatus.all { it.unidentified == false })
        // No timer, so no start for one.
        assertNull(sent.expirationStartTimestamp)
        assertEquals(padding, transcript.syncMessage!!.padding)
    }

    @Test
    fun `a view-once transcript goes without its attachments, and a timer starts when it was sent`() {
        val viewOnce = Content(
            dataMessage = DataMessage(
                timestamp = at, isViewOnce = true, expireTimer = 3600,
                attachments = listOf(AttachmentPointer(contentType = "image/jpeg"))
            )
        )
        val sent = OwedTranscripts.transcriptOf(viewOnce, at, listOf(ada.toByteString() to null), at + 5, okio.ByteString.EMPTY)!!
            .syncMessage!!.sent!!
        assertTrue(sent.message!!.attachments.isEmpty())
        assertEquals(at + 5, sent.expirationStartTimestamp)
    }

    @Test
    fun `nothing to describe is nothing owed`() {
        assertNull(OwedTranscripts.transcriptOf(Content(), at, emptyList(), at, okio.ByteString.EMPTY))
    }

    // -- sending it later ------------------------------------------------------------------------

    private fun owed(ts: Long) = OwedTranscripts.Owed(ts, Content(), attempts = 0, owedSince = ts)

    @Test
    fun `a retry sends under the original timestamp, and settles it`() {
        val sentUnder = mutableListOf<Long>()
        val settled = mutableListOf<Long>()
        val went = OwedTranscripts.retry(
            listOf(owed(at)),
            otherDevices = { true },
            send = { _, ts -> sentUnder += ts; true },
            settled = { settled += it },
            failedAgain = { _, _ -> error("not refused") }
        )
        assertEquals(1, went)
        assertEquals(listOf(at), sentUnder)
        assertEquals(listOf(at), settled)
    }

    @Test
    fun `a rate limit puts it off by the server's wait and stops the round`() {
        val tried = mutableListOf<Long>()
        val putOff = mutableListOf<Pair<Long, Long?>>()
        val went = OwedTranscripts.retry(
            listOf(owed(at), owed(at + 1)),
            otherDevices = { true },
            send = { _, ts -> tried += ts; throw rateLimited },
            settled = { error("not sent") },
            failedAgain = { entry, wait -> putOff += entry.sentTimestamp to wait }
        )
        assertEquals(0, went)
        assertEquals(listOf(at), tried)
        assertEquals(listOf(at to 90_000L), putOff)
    }

    @Test
    fun `with no other device left there is nobody to tell`() {
        val settled = mutableListOf<Long>()
        OwedTranscripts.retry(
            listOf(owed(at)),
            otherDevices = { false },
            send = { _, _ -> error("nothing to send to") },
            settled = { settled += it },
            failedAgain = { _, _ -> error("not tried") }
        )
        assertEquals(listOf(at), settled)
    }

    @Test
    fun `the wait doubles from a minute to an hour, and never undercuts the server`() {
        val now = 1_000L
        assertEquals(now + 60_000L, OwedTranscripts.nextAttemptAt(0, now, null))
        assertEquals(now + 120_000L, OwedTranscripts.nextAttemptAt(1, now, null))
        assertEquals(now + 3_600_000L, OwedTranscripts.nextAttemptAt(20, now, null))
        assertEquals(now + 7_200_000L, OwedTranscripts.nextAttemptAt(0, now, 7_200_000L))
        assertEquals(now + 60_000L, OwedTranscripts.nextAttemptAt(0, now, 5_000L))
    }
}
