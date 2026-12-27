package com.wanderwildwood.kotozute.signalstore

import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.internal.push.DataMessage

/**
 * What a message answers, when that may be a message in a group.
 *
 * Signal lets somebody answer a group message in private: the answer goes to the one-to-one
 * conversation, and its quote names the group the question was asked in (upstream b139066a37).
 */
internal object PrivateReply {

    /** @param groupId the group the quoted message is in, or blank for this conversation. */
    data class Quoted(val sentAt: Long, val groupId: String)

    private val NOTHING = Quoted(0L, "")

    /**
     * Reads a quote by upstream's rules (`DataMessageProcessor`).
     *
     * A quote that names a group is taken only in a one-to-one conversation, and only when it
     * quotes the person being answered: ourselves in a message that reached us, [counterpart]
     * in one of our own synced from another device. Anything else could point a reader at a
     * message in a group the sender has no business naming, so the quote is dropped and the
     * message stays.
     *
     * @param inGroup whether the message itself was sent to a group.
     */
    fun read(
        quote: DataMessage.Quote?,
        inGroup: Boolean,
        outgoing: Boolean,
        selfAci: String?,
        counterpart: String
    ): Quoted {
        val sentAt = quote?.id ?: return NOTHING
        val group = quote.groupId ?: return Quoted(sentAt, "")
        if (inGroup) return NOTHING
        val author = ServiceId.ACI.parseOrNull(quote.authorAci, quote.authorAciBinary)?.toString()
        val answered = if (outgoing) counterpart else selfAci
        if (author == null || author != answered) return NOTHING
        // The same encoding a group's thread key uses, so the two match as they stand. An id
        // that is no group's at all matches none, and is shown as a group that is not here.
        return Quoted(sentAt, java.util.Base64.getEncoder().encodeToString(group.toByteArray()).ifEmpty { NO_GROUP })
    }

    /** A group's id as it goes on the wire, or null for none. The reverse of [read]'s. */
    fun groupIdBytes(groupId: String): okio.ByteString? =
        groupId.takeIf { it.isNotBlank() && it != NO_GROUP }
            ?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
            ?.let { okio.ByteString.of(*it) }

    /**
     * The one-to-one conversation a private reply to this group message goes to, or null when
     * it cannot be answered that way.
     *
     * Upstream's `MenuState.canReplyPrivately`: somebody else's message, in a group. A sender
     * known only by a phone-number identity is left out, since the reply has to name an account.
     */
    fun conversationFor(threadKey: String, outgoing: Boolean, senderUuid: String, selfAci: String?): String? {
        if (!threadKey.startsWith("group:") || outgoing) return null
        val author = ServiceId.ACI.parseOrNull(senderUuid)?.toString() ?: return null
        return if (author == selfAci) null else "direct:$author"
    }

    /** Stands for an id that arrived empty; no thread key can equal it. */
    private const val NO_GROUP = "?"
}
