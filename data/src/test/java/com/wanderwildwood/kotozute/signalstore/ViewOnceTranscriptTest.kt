package com.wanderwildwood.kotozute.signalstore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.GroupContextV2
import org.whispersystems.signalservice.internal.push.SyncMessage
import java.util.UUID

/**
 * A view-once message sent from another device arrives here without its picture.
 *
 * The sending device strips the attachments from the transcript of a view-once message (as
 * [OwedTranscripts.transcriptOf] does for our own), so the copy carries the view-once flag and
 * nothing else. In a group the group's context is on it too, and it was read as a group update:
 * "Updated the group." where the view-once message should have been. Upstream 9f48afc51d.
 */
class ViewOnceTranscriptTest {

    private val masterKey = okio.ByteString.of(*ByteArray(32) { it.toByte() })

    @Test
    fun `a group view-once transcript is a sent view-once message, not a group update`() {
        val m = normalize(
            SyncMessage.Sent(
                timestamp = AT,
                message = DataMessage(
                    timestamp = AT,
                    isViewOnce = true,
                    groupV2 = GroupContextV2(masterKey = masterKey, revision = 4)
                )
            )
        )
        assertNotNull(m)
        assertTrue(m!!.viewOnce)
        assertTrue(m.outgoing)
        assertFalse(m.update)
        assertEquals("", m.body)
    }

    @Test
    fun `a direct view-once transcript is a sent view-once message`() {
        val m = normalize(
            SyncMessage.Sent(
                destinationServiceId = ada.toString(),
                timestamp = AT,
                message = DataMessage(timestamp = AT, isViewOnce = true)
            )
        )
        assertNotNull(m)
        assertTrue(m!!.viewOnce)
        assertTrue(m.outgoing)
        assertFalse(m.update)
    }

    @Test
    fun `a group update that is not view-once is still a group update`() {
        val m = normalize(
            SyncMessage.Sent(
                timestamp = AT,
                message = DataMessage(timestamp = AT, groupV2 = GroupContextV2(masterKey = masterKey, revision = 4))
            )
        )
        assertNotNull(m)
        assertTrue(m!!.update)
        assertEquals("Updated the group.", m.body)
    }

    private fun normalize(sent: SyncMessage.Sent) = ContentNormalizer.normalize(
        Content(syncMessage = SyncMessage(sent = sent)),
        EnvelopeMetadata(
            sourceServiceId = ServiceId.ACI.from(self),
            sourceE164 = null,
            sourceDeviceId = 2,
            sealedSender = false,
            groupId = null,
            destinationServiceId = ServiceId.ACI.from(self),
            ciphertextMessageType = 0
        ),
        self.toString(),
        null
    )

    private companion object {
        const val AT = 1_789_646_040_389L
        val self: UUID = UUID(0L, 1L)
        val ada: ServiceId = ServiceId.ACI.from(UUID(0L, 2L))
    }
}
