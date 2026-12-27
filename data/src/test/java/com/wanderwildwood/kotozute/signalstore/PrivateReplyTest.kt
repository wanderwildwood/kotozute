package com.wanderwildwood.kotozute.signalstore

import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.SyncMessage
import java.util.Base64
import java.util.UUID

/** A reply in private to something said in a group. See [PrivateReply]. */
class PrivateReplyTest {

    private val self = ServiceId.ACI.from(UUID.randomUUID())
    private val ada = ServiceId.ACI.from(UUID.randomUUID())
    private val tomas = ServiceId.ACI.from(UUID.randomUUID())
    private val asked = 1_789_646_040_389L
    private val group = ByteArray(32) { (it + 1).toByte() }.toByteString()
    private val groupKey = Base64.getEncoder().encodeToString(group.toByteArray())

    private fun quote(author: ServiceId.ACI, groupId: ByteString? = group) =
        DataMessage.Quote(id = asked, authorAci = author.toString(), text = "Who has the key?", groupId = groupId)

    private fun incoming(quote: DataMessage.Quote?) = normalize(
        from = ada, Content(dataMessage = DataMessage(body = "I do", timestamp = asked + 20, quote = quote))
    )

    private fun sentTo(to: ServiceId.ACI, quote: DataMessage.Quote?) = normalize(
        from = self,
        Content(syncMessage = SyncMessage(sent = SyncMessage.Sent(
            destinationServiceId = to.toString(),
            timestamp = asked + 20,
            message = DataMessage(body = "I do", timestamp = asked + 20, quote = quote)
        )))
    )

    private fun normalize(from: ServiceId.ACI, content: Content) = ContentNormalizer.normalize(
        content,
        EnvelopeMetadata(from, null, 2, false, null, self, CiphertextMessage.WHISPER_TYPE),
        self.toString(),
        null
    )!!

    @Test
    fun `their private reply to what we said in a group names the group`() {
        val m = incoming(quote(self))
        assertEquals("direct:$ada", m.threadKey)
        assertEquals(asked, m.quoteTs)
        assertEquals(groupKey, m.quoteGroupId)
    }

    @Test
    fun `our own private reply from another device names the group`() {
        val m = sentTo(ada, quote(ada))
        assertEquals("direct:$ada", m.threadKey)
        assertEquals(asked, m.quoteTs)
        assertEquals(groupKey, m.quoteGroupId)
    }

    @Test
    fun `an author sent only as bytes is read too`() {
        val m = incoming(DataMessage.Quote(id = asked, authorAciBinary = self.toByteString(), groupId = group))
        assertEquals(groupKey, m.quoteGroupId)
    }

    @Test
    fun `an ordinary reply names no group`() {
        val m = incoming(quote(self, groupId = null))
        assertEquals(asked, m.quoteTs)
        assertEquals("", m.quoteGroupId)
    }

    @Test
    fun `a private reply quoting somebody else keeps its words and loses the quote`() {
        for (m in listOf(incoming(quote(tomas)), incoming(quote(ada)), sentTo(ada, quote(tomas)), sentTo(ada, quote(self)))) {
            assertEquals("I do", m.body)
            assertEquals(0L, m.quoteTs)
            assertEquals("", m.quoteGroupId)
        }
    }

    @Test
    fun `a quote naming a group is dropped in a group`() {
        val read = PrivateReply.read(quote(self), inGroup = true, outgoing = false, self.toString(), "group:abc")
        assertEquals(PrivateReply.Quoted(0L, ""), read)
    }

    @Test
    fun `an id that is no group's still says it was a group`() {
        for (odd in listOf(ByteString.EMPTY, byteArrayOf(1, 2, 3).toByteString())) {
            val m = incoming(quote(self, groupId = odd))
            assertEquals(asked, m.quoteTs)
            assertEquals(false, m.quoteGroupId.isEmpty())
        }
    }

    @Test
    fun `no quote is no quote`() {
        assertEquals(0L, incoming(null).quoteTs)
        assertEquals("", incoming(null).quoteGroupId)
    }
}
