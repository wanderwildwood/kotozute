package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.signal.BridgeMessage
import org.json.JSONArray
import org.json.JSONObject
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage

/**
 * Turns a decrypted [Content] into the [BridgeMessage] the app already knows how to file.
 *
 * A port of the bridge's `normalize.go`, and deliberately a *faithful* one. The whole Realm
 * rail -- threads, previews, reactions, expiry, the merged inbox -- already consumes
 * BridgeMessage, and every rule below was arrived at by something going wrong once. Deriving
 * them again from the protobuf would be re-litigating those bugs, and worse, any drift in the
 * thread key would file messages into *new* threads beside the existing ones rather than into
 * them.
 *
 * (The name `BridgeMessage` is now a misnomer -- nothing here goes near a bridge. Renaming it
 * touches the whole rail and belongs in its own change, not this one.)
 *
 * The subtlety that costs a broken thread if missed: a message the user sent from another
 * device arrives as `syncMessage.sent` with the **recipient** in the destination, while
 * everyone else's arrives as `dataMessage` with the **sender** in the envelope source. Both
 * are real messages in the same thread, and they identify the counterpart from opposite ends.
 */
internal object ContentNormalizer {

    /**
     * The words written into a message's body when Signal sent something this app draws as a
     * line of text: a sticker with no single emoji, a call, a group change, a poll, a card.
     *
     * The app passes these from strings.xml (see `SignalStore.placeholders`), so a row is
     * written in the phone's language. The defaults are the same American English, for the
     * tests and for anything that has no Context; this object has no resources of its own.
     *
     * [contact] is a format with one `%1$s` for the person's name.
     */
    data class Placeholders(
        val sticker: String = "(sticker)",
        val groupCall: String = "Group call",
        val groupCreated: String = "Created the group.",
        val groupUpdated: String = "Updated the group.",
        val poll: String = "(a poll)",
        val pollEnded: String = "(a poll ended)",
        val contact: String = "(contact) %1\$s",
        val contactCard: String = "(a contact card)",
        val payment: String = "(a payment)",
        val gift: String = "(a gift)",
        val unsupported: String = "(a message this version of the app cannot show)"
    ) {
        fun contactNamed(name: String): String = String.format(contact, name)
    }

    // Why [normalize] returned null, as [SentCopyLedger] keeps it. Short and fixed: they go on
    // the Connection line as they are.
    const val NO_MESSAGE = "no message in it"
    const val RECIPIENT_UPDATE = "recipient update"
    const val NO_THREAD = "no conversation to file it in"
    const val TIMER_CHANGE = "timer change"
    const val PROFILE_KEY_UPDATE = "profile key update"
    const val DELETE = "delete"
    const val ADMIN_DELETE = "admin delete"
    const val NO_TIMESTAMP = "no timestamp"
    const val REACTION_NOT_ONE_EMOJI = "reaction not one emoji"
    const val POLL_OR_PIN = "poll or pin"

    /**
     * How many body ranges are worth expanding, which is upstream's
     * `DataMessageProcessor.BODY_RANGE_PROCESSING_LIMIT`.
     */
    private const val BODY_RANGE_LIMIT = 250

    /**
     * `AttachmentPointer.Flags.VOICE_MESSAGE`, from `SignalService.proto:923`.
     *
     * Named rather than written as a literal 1 where it is used: the neighbouring flags are
     * BORDERLESS (2) and GIF (8), and a bare `1` in a mask reads like a boolean.
     */
    private const val VOICE_MESSAGE_FLAG = 1

    /** `AttachmentPointer.Flags.GIF`. See [isGif]. */
    private const val GIF_FLAG = 8

    /**
     * Exposed for the self-check. The derivation is the part worth pinning: it is a pure
     * function of the master key, and getting it wrong produces a stable, plausible, wrong
     * thread key rather than an error.
     */
    internal fun groupIdForCheck(masterKey: ByteArray): String =
        groupIdOf(DataMessage(groupV2 = org.whispersystems.signalservice.internal.push.GroupContextV2(
            masterKey = okio.ByteString.of(*masterKey)
        )))


    /**
     * @return the message to store, or null for traffic that is not one -- typing indicators,
     *   config sync, receipts, and expiration-timer changes.
     */
    fun normalize(
        content: Content,
        metadata: EnvelopeMetadata,
        selfAci: String?,
        selfE164: String?,
        /**
         * What to call somebody a message mentions. See [withMentions] -- without it a mention
         * is a placeholder character and nothing else.
         */
        nameFor: (String) -> String? = { null },
        /**
         * The original sent timestamp of the message whose latest edit was sent at the given
         * time, by the given author, or null when no message here has that edit. See
         * `SignalMessage.revisionTs`.
         */
        originalOf: (author: String, revisionSentAt: Long) -> Long? = { _, _ -> null },
        /**
         * What a sticker, a call, a group change and the rest say when they are written as the
         * message's words. The app passes them from strings.xml; see [Placeholders].
         */
        words: Placeholders = Placeholders(),
        /**
         * Told why, whenever this returns null: a short machine reason, and whether the
         * content was not a message on purpose (a recipient update, a timer change) or was one
         * that could not be filed. Only ever a reason, never anything the message said. See
         * [SentCopyLedger], which is what listens.
         */
        ended: (reason: String, onPurpose: Boolean) -> Unit = { _, _ -> }
    ): BridgeMessage? {
        var authorUuid = metadata.sourceServiceId.toString()
        var authorNumber = metadata.sourceE164.orEmpty()

        val dataMessage: DataMessage
        var outgoing: Boolean
        var counterpartUuid: String
        var counterpartNumber: String

        val sent = content.syncMessage?.sent

        // When a message is an edit, the timestamp that identifies it is the *original's*.
        // That is what makes an edit land on the message it edits: the row's id is author and
        // timestamp, so reusing the original's timestamp updates that row in place instead of
        // adding a second bubble, and keeps it where it already sits in the thread rather than
        // jumping it to the end.
        var editTarget: Long? = null

        when {
            sent?.message != null -> {
                dataMessage = sent.message!!
                outgoing = true
                // The author comes from the envelope rather than from selfAci, so this stays
                // correct even before self has been worked out.
                if (authorUuid.isBlank()) authorUuid = selfAci.orEmpty()
                counterpartUuid = destinationServiceIdOf(sent)
                counterpartNumber = sent.destinationE164.orEmpty()
            }
            content.dataMessage != null -> {
                dataMessage = content.dataMessage!!
                outgoing = false
                counterpartUuid = authorUuid
                counterpartNumber = authorNumber
            }
            // An edit of something we sent, synced from the device that made it.
            sent?.editMessage?.dataMessage != null -> {
                dataMessage = sent.editMessage!!.dataMessage!!
                outgoing = true
                editTarget = sent.editMessage!!.targetSentTimestamp
                if (authorUuid.isBlank()) authorUuid = selfAci.orEmpty()
                counterpartUuid = destinationServiceIdOf(sent)
                counterpartNumber = sent.destinationE164.orEmpty()
            }
            // Somebody editing what they sent us.
            content.editMessage?.dataMessage != null -> {
                dataMessage = content.editMessage!!.dataMessage!!
                outgoing = false
                editTarget = content.editMessage!!.targetSentTimestamp
                counterpartUuid = authorUuid
                counterpartNumber = authorNumber
            }
            // Receipts, typing, call signalling, sender-key distribution: real traffic, but
            // nothing that belongs in a thread as a message. A transcript lands here when it
            // carries neither a message nor an edit -- a story, which this app does not keep.
            else -> {
                ended(NO_MESSAGE, true)
                return null
            }
        }

        // ⚠ A recipient update is not a message, and was being stored as one.
        //
        // When a group send finishes reaching more of its members the primary sends the *same*
        // transcript again with `isRecipientUpdate` set, carrying only who it reached. Read as
        // a message it rewrote the row it named, once per update. Upstream short-circuits
        // before it even looks at the nested data message: `if (sent.isRecipientUpdate == true)
        // { handleGroupRecipientUpdate(...); return }`, and what that handler does is adjust
        // per-recipient receipt status -- something this app does not keep, so there is nothing
        // to apply and nothing to store.
        if (sent?.isRecipientUpdate == true) {
            ended(RECIPIENT_UPDATE, true)
            return null
        }

        val groupId = groupIdOf(dataMessage)

        val threadKey = threadKeyFor(
            outgoing = outgoing,
            counterpartUuid = counterpartUuid,
            counterpartNumber = counterpartNumber,
            groupId = groupId,
            selfAci = selfAci,
            selfE164 = selfE164
        ) ?: run {
            ended(NO_THREAD, false)
            return null
        }

        // A timer change carries no message. Signal shows it as an event in the thread; kept
        // as a message it would be an empty bubble, and kept as one that never expires it
        // would be a permanent record of a conversation being made impermanent.
        //
        // ⚠ Told apart by the flag Signal sets for exactly this, not by guessing. The guess
        // this replaces -- "has an expireTimerVersion and no body, attachments or reaction" --
        // was not a test for a timer change at all: a modern Signal sets expireTimerVersion on
        // **every** message it sends, so the condition reduced to "has no body, attachments or
        // reaction", and every sticker-only message, shared contact and quote-only reply was
        // silently discarded before it could be stored. It also made the sticker fallback
        // below unreachable for any current sender.
        if (isExpirationUpdate(dataMessage)) {
            ended(TIMER_CHANGE, true)
            return null
        }

        // A message whose whole purpose is to hand over a new profile key.
        //
        // ⚠ It arrived as an **empty bubble**, which is the fault [describe] exists to prevent
        // and could not: there is no field on it to recognise. Body empty, no attachment, no
        // reaction, no group context, nothing for any arm of `describe` to name -- so it fell
        // through every one of them to `null` and was stored blank. Somebody changes their
        // profile name or picture, or rotates after a block, and a silent gap appears in the
        // conversation.
        //
        // Upstream does not insert it either: `SyncMessageProcessor:286` logs "Sent transcript
        // for a profile key update. Nothing to insert." and `SignalServiceProtoUtil.kt:77`
        // defines the predicate this mirrors.
        //
        // ⚠ Dropping it loses nothing. The key is not read from here: `SignalReceiver`'s
        // `rememberProfileKey` takes it straight off `content.dataMessage.profileKey`, before
        // this runs and regardless of what this returns.
        if (isProfileKeyUpdate(dataMessage)) {
            ended(PROFILE_KEY_UPDATE, true)
            return null
        }

        // ⚠ A withdrawal is not a message either, and it was being stored as one. Signal's
        // `DataMessageProcessor` dispatches on a `when`: `message.hasRemoteDelete` takes its
        // own branch and never reaches `handleTextMessage`, so a remote delete removes the
        // message it names and inserts nothing. Here it was applied *and* normalized, leaving
        // an empty row behind -- which on screen is a date header with nothing under it,
        // sitting where the message that was taken back used to be. The withdrawal is handled
        // in the receiver; there is nothing left for this to store.
        if (dataMessage.delete != null) {
            ended(DELETE, true)
            return null
        }

        // ⚠ Nor an admin's removal, for the same reason and with worse consequences. An
        // `adminDelete` is a group administrator taking somebody else's message down for
        // everybody; it names a target and carries no content of its own. It was neither
        // filtered here nor acted on, so it was stored as a blank row *and* the message it
        // named survived -- so a removal for everyone left the message fully readable on this
        // phone with an empty bubble beside it. Upstream gives it its own arm of the `when`
        // (`handleAdminRemoteDelete`) which marks the target deleted and inserts nothing.
        // Acting on it is [SignalReceiver]'s job; not storing it is this one's.
        if (dataMessage.adminDelete != null) {
            ended(ADMIN_DELETE, true)
            return null
        }

        // ⚠ An edit is a rewrite of a row this app already holds, and the row it rewrites is
        // chosen by author and timestamp alone -- so an edit carrying a *different* group
        // context would move somebody's message into another conversation. Signal resolves an
        // edit against the original's thread; here the honest equivalent is to refuse one that
        // disagrees, because the original's thread is not known at this layer.
        // ⚠ The check that used to be here dropped every group edit anybody else made.
        //
        // It read "an edit, in a group, with no group context on either dataMessage" -- but in
        // the incoming-edit branch `content.dataMessage` is null by the ordering of the `when`
        // above, and `syncMessage.sent.editMessage` is null too, so both of those clauses were
        // always true and the condition collapsed to "an edit, in a group". Every edit from
        // every other group member was discarded. In the *sync* branch the last clause re-read
        // the very dataMessage `groupId` was taken from, so it was always false and our own
        // edits sailed through -- which is why it looked like editing worked when tested alone.
        //
        // And it let through the case it was written for: an edit carrying **no** group at all
        // was not caught, so `threadKeyFor` gave it `direct:<sender>` and the original group
        // row was rewritten into a one-to-one thread.
        //
        // Signal's test is two-sided -- `validGroup = groupId == targetThreadRecipient.groupId
        // .orNull()` -- and it is made where the target message is known, which is not here.
        // So it is made in the store instead: a row never changes the conversation it is in.

        // The original's timestamp for an edit, its own for anything else. An edit naming no
        // target is not an edit of anything and there is nothing to apply it to.
        // An edit may name the original or any later revision; the row is always the original.
        val resolvedTarget = editTarget?.let { target -> originalOf(authorUuid, target) ?: target }
        // A transcript's own timestamp when the message inside carries none. Upstream files a
        // sent transcript under `sent.timestamp` alone (`SyncMessageProcessor`, every
        // `sentTimeMillis = sent.timestamp!!`) and never drops one for this; the two are the
        // same number whenever both are there, so the message's own is still read first.
        val timestamp = resolvedTarget
            ?: dataMessage.timestamp?.takeIf { it > 0L }
            ?: sent?.timestamp?.takeIf { editTarget == null && sent?.message != null && it > 0L }
            ?: 0L
        if (timestamp == 0L) {
            ended(NO_TIMESTAMP, false)
            return null
        }

        // A dataMessage whose author is our own account is Note to Self -- our own group and
        // direct sends come back as a sync instead, so this is the only case. The user wrote
        // it, so it belongs on the outgoing side.
        if (!outgoing && !selfAci.isNullOrBlank() && authorUuid == selfAci) outgoing = true

        val reaction = dataMessage.reaction
        // ⚠ A reaction is one emoji (upstream DataMessageProcessor and SyncMessageProcessor drop
        // the rest). Whatever else the sender put there would be stored and shown as the reaction.
        // Dropped whole, not stripped to a reaction-less row, which would read as a blank message.
        if (reaction != null && !SingleEmoji.isSingleEmoji(reaction.emoji)) {
            ended(REACTION_NOT_ONE_EMOJI, false)
            return null
        }
        val viewOnce = dataMessage.isViewOnce == true

        var body = dataMessage.body.orEmpty()
        // A sticker with no caption. The image lives in a pack this app cannot draw, but a
        // bubble saying which one it was is the truth and a hole in the thread is not. The
        // emoji the pack assigns is what Signal falls back to in its own notifications.
        //
        // ⚠ Only when it is one emoji (upstream 0ab9936dec). The field is whatever the sender's
        // client wrote, and a sentence in it would stand in the thread and the notification as
        // if it were what they said.
        if (body.isEmpty() && dataMessage.sticker != null) {
            body = dataMessage.sticker?.emoji?.takeIf { SingleEmoji.isSingleEmoji(it) } ?: words.sticker
        }
        // ⚠ At most 250, which is upstream's `BODY_RANGE_PROCESSING_LIMIT` and applied at
        // every path that touches body ranges. Ranges may overlap and are only bounds-checked,
        // so a short body can legitimately carry tens of thousands of in-bounds mention ranges
        // -- each of which expands to a name. Uncapped, one small message becomes an enormous
        // string built on the receive thread.
        val (named, styles) = withMentions(body, dataMessage.bodyRanges.take(BODY_RANGE_LIMIT), nameFor)
        body = named

        // Not a bubble in anybody's client. A vote belongs to its poll and a pin belongs to
        // the message it pins; both were being stored as a row with nothing in it, which is a
        // blank line in the conversation where nothing happened.
        if (isNotAMessage(dataMessage)) {
            ended(POLL_OR_PIN, true)
            return null
        }

        // Something this app cannot draw. Signal always shows *something* -- the whole point
        // of a conversation is that it accounts for itself -- and an empty bubble is this
        // app's own invention, arrived at by having no case for the message rather than by
        // deciding anything. The sticker line above is the same idea and was already here.
        //
        // Some of those are not messages at all but things that happened -- a call, a group
        // change, a poll closing -- and upstream draws those as update rows (`isCallLog`,
        // `isGroupAction`, `isPollTerminate` in `MessageRecord.isUpdate`).
        //
        // ⚠ Not a view-once message. The transcript of one sent from another device comes
        // without its attachments (the sender strips them, as [OwedTranscripts] does), so it
        // has nothing here but the flag -- and in a group, the group's context, which read it
        // as "Updated the group." Upstream 9f48afc51d files it as a sent view-once message.
        var update = false
        if (body.isEmpty() && dataMessage.attachments.isEmpty() && reaction == null && !viewOnce) {
            describe(dataMessage, words)?.let {
                body = it
                update = isEvent(dataMessage)
            }
        }

        // A group call is one line per call, not one per person joining it: every member who
        // joins sends the group an update, and each was its own unread "(a call)" bubble with a
        // notification. Signal keeps one call row per era (`CallTable` keys group calls on the
        // era id) and does not ring for the update itself, only for a ring.
        val groupCallEra = dataMessage.groupCallUpdate?.eraId?.takeIf {
            it.isNotBlank() && groupId.isNotBlank() && body == describe(dataMessage, words)
        }

        val quoted = PrivateReply.read(
            quote = dataMessage.quote,
            inGroup = groupId.isNotBlank(),
            outgoing = outgoing,
            selfAci = selfAci,
            counterpart = threadKey.removePrefix("direct:")
        )

        return BridgeMessage(
            id = groupCallEra?.let { groupCallIdFor(groupId, it) } ?: messageIdFor(authorUuid, authorNumber, timestamp),
            update = update,
            threadKey = threadKey,
            ts = timestamp,
            senderUuid = authorUuid,
            senderNumber = authorNumber,
            outgoing = outgoing,
            body = body,
            groupId = groupId,
            quoteTs = quoted.sentAt,
            quoteGroupId = quoted.groupId,
            // Our own messages are not unread.
            read = outgoing || groupCallEra != null,
            source = "live",
            attachmentsJson = attachmentsJson(dataMessage, viewOnce),
            stylesJson = BodyStyles.encode(styles),
            // A poll's question is its body, as upstream files it; the options and votes ride
            // beside. One that breaks upstream's limits is described, not drawn.
            pollJson = dataMessage.pollCreate?.let { p ->
                Polls.create(p.question.orEmpty(), p.allowMultiple == true, p.options)?.let(Polls::encode)
            }.orEmpty(),
            // When this message's time runs out, or 0 for "the clock has not started".
            //
            // ⚠ An incoming message does not start counting until it is read. It used to start
            // at the moment it was decrypted, on the reasoning that erring early was safe --
            // it is not. A thirty-second message that arrives while the phone is in a pocket
            // was deleted before its reader ever saw it: a real message, gone, with no trace
            // and nothing to say it had been there. Signal keeps the deadline unstarted until
            // the message is actually read, and markRead sets it here.
            //
            // Our own sent message is different: it has been seen by definition, and the
            // primary tells us when its clock began. That timestamp is the primary's, not this
            // device's, so a linked phone that was asleep does not restart the countdown.
            expiresAt = (dataMessage.expireTimer ?: 0).takeIf { it > 0 }?.let { seconds ->
                when {
                    !outgoing -> 0L
                    sent?.expirationStartTimestamp?.takeIf { it > 0 } != null ->
                        sent.expirationStartTimestamp!! + seconds * 1000L
                    // ⚠ The primary's send time, never this device's clock. A transcript
                    // drained after the phone has been offline would otherwise restart the
                    // countdown from the moment of draining, so a sent disappearing message
                    // outlives its timer on exactly the device that was switched off.
                    // Upstream passes `sent.expirationStartTimestamp ?: 0` and lets zero mean
                    // "not started"; the only time it substitutes anything, it substitutes the
                    // primary's own `sent.timestamp`.
                    sent != null -> (sent.timestamp ?: 0L).takeIf { it > 0 }
                        ?.let { it + seconds * 1000L } ?: 0L
                    else -> System.currentTimeMillis() + seconds * 1000L
                }
            } ?: 0L,
            expiresInSeconds = (dataMessage.expireTimer ?: 0).toLong(),
            viewOnce = viewOnce,
            reactionEmoji = reaction?.emoji.orEmpty(),
            reactionTarget = reaction?.let { r ->
                // Both fields, as everywhere else. Reading only the binary twin loses every
                // reaction from a client that fills the string one -- Desktop, iOS, anything
                // signal-cli-shaped -- and it loses them silently: the target resolves to
                // ":<timestamp>", matches no row, and the reaction is simply never shown.
                val target = org.signal.core.models.ServiceId
                    .parseOrNull(r.targetAuthorAci, r.targetAuthorAciBinary)
                    ?.toString()
                    .orEmpty()
                "$target:${r.targetSentTimestamp ?: 0}"
            }.orEmpty(),
            reactionRemove = reaction?.remove == true,
            groupMasterKey = dataMessage.groupV2?.masterKey?.toByteArray(),
            revisionTs = if (editTarget != null) dataMessage.timestamp ?: 0L else 0L
        )
    }

    /** A conversation's disappearing-messages timer, as one message changed it. */
    /** A vote on a poll, or a poll ended, in this content. See [PollAction]. */
    fun pollActionIn(content: Content, metadata: EnvelopeMetadata, selfAci: String?, selfE164: String?): PollAction? {
        val sent = content.syncMessage?.sent
        val dataMessage = sent?.message ?: content.dataMessage ?: return null
        val vote = dataMessage.pollVote
        val end = dataMessage.pollTerminate
        if (vote == null && end == null) return null
        val outgoing = sent?.message != null
        val by = if (outgoing) selfAci.orEmpty() else metadata.sourceServiceId.toString()
        val threadKey = threadKeyFor(
            outgoing = outgoing,
            counterpartUuid = if (outgoing) destinationServiceIdOf(sent!!) else metadata.sourceServiceId.toString(),
            counterpartNumber = if (outgoing) sent!!.destinationE164.orEmpty() else metadata.sourceE164.orEmpty(),
            groupId = groupIdOf(dataMessage),
            selfAci = selfAci,
            selfE164 = selfE164
        ) ?: return null
        val sentAt = dataMessage.timestamp ?: 0L
        return if (vote != null) {
            val author = org.signal.core.models.ServiceId.parseOrNull(vote.targetAuthorAciBinary?.toByteArray())
                ?.toString() ?: return null
            PollAction(threadKey, by, sentAt, author, vote.targetSentTimestamp ?: return null, false, vote.voteCount ?: 0, vote.optionIndexes)
        } else {
            // Only the one who asked can end a poll, so the poll is theirs.
            PollAction(threadKey, by, sentAt, by, end!!.targetSentTimestamp ?: return null, true, 0, emptyList())
        }
    }

    /** The pin or unpin in this content, if it carries one. */
    fun pinIn(content: Content, metadata: EnvelopeMetadata, selfAci: String?, selfE164: String?): PinChange? {
        val sent = content.syncMessage?.sent
        val dataMessage = sent?.message ?: content.dataMessage ?: return null
        val pin = dataMessage.pinMessage
        val unpin = dataMessage.unpinMessage
        if (pin == null && unpin == null) return null
        val targetAuthor = org.signal.core.models.ServiceId.parseOrNull(
            (pin?.targetAuthorAciBinary ?: unpin?.targetAuthorAciBinary)?.toByteArray()
        )?.toString() ?: return null
        val targetSentAt = pin?.targetSentTimestamp ?: unpin?.targetSentTimestamp ?: return null
        val outgoing = sent?.message != null
        val threadKey = threadKeyFor(
            outgoing = outgoing,
            counterpartUuid = if (outgoing) destinationServiceIdOf(sent!!) else metadata.sourceServiceId.toString(),
            counterpartNumber = if (outgoing) sent!!.destinationE164.orEmpty() else metadata.sourceE164.orEmpty(),
            groupId = groupIdOf(dataMessage),
            selfAci = selfAci,
            selfE164 = selfE164
        ) ?: return null
        val sentAt = dataMessage.timestamp ?: 0L
        val until = when {
            pin == null -> 0L
            pin.pinDurationForever == true -> Long.MAX_VALUE
            (pin.pinDurationSeconds ?: 0) > 0 -> sentAt + pin.pinDurationSeconds!! * 1000L
            else -> return null
        }
        return PinChange(
            threadKey, if (outgoing) selfAci.orEmpty() else metadata.sourceServiceId.toString(),
            sentAt, targetAuthor, targetSentAt, pin != null, until
        )
    }

    data class TimerUpdate(
        val threadKey: String,
        val seconds: Long,
        val version: Int,
        /** Who set it, when the message said only that: a change to announce, not just obey. */
        val setBy: String? = null,
        val sentAt: Long = 0L
    )

    /**
     * The timer change in this content, if it is one.
     *
     * Extracted rather than folded into [normalize] because a timer change is not a message
     * and [normalize] answers only with messages -- but the change still has to reach the
     * conversation, which is the whole of what was missing: the timer was detected, discarded,
     * and never stored anywhere, so every reply this phone sent carried no timer at all.
     */
    fun timerUpdateIn(
        content: Content,
        metadata: EnvelopeMetadata,
        selfAci: String?,
        selfE164: String?
    ): TimerUpdate? {
        val sent = content.syncMessage?.sent
        val dataMessage = sent?.message ?: content.dataMessage ?: return null

        // ⚠ Every message carries the timer it was written under, and it was only ever being
        // read off the one message that announces a change.
        //
        // Signal treats the `expireTimer` on any message as authoritative and repairs the
        // thread from it -- `handlePossibleExpirationUpdate` runs on ordinary messages and on
        // sync transcripts alike, and acts whenever the message's timer disagrees with the
        // thread's or carries a newer version. Learning it only from the flagged envelope
        // means missing that one envelope -- linking after the timer was set, an expired queue,
        // a decryption that failed -- leaves the conversation at zero for ever, with every
        // later message quietly not disappearing.
        //
        // ⚠ And never for a group. A GV2 timer lives in the group's own state, so upstream
        // refuses this form outright: "Expiration update received for GV2. Ignoring." Taking
        // it would let one flagged message overwrite the timer read from group state and pin
        // the version so later real updates are rejected as old.
        val groupId = groupIdOf(dataMessage)
        if (groupId.isNotBlank()) return null
        if (dataMessage.expireTimer == null && !isExpirationUpdate(dataMessage)) return null

        val outgoing = sent?.message != null
        val counterpartUuid = if (outgoing) destinationServiceIdOf(sent!!) else metadata.sourceServiceId.toString()
        val counterpartNumber = if (outgoing) sent!!.destinationE164.orEmpty() else metadata.sourceE164.orEmpty()
        val threadKey = threadKeyFor(
            outgoing = outgoing,
            counterpartUuid = counterpartUuid,
            counterpartNumber = counterpartNumber,
            groupId = groupId,
            selfAci = selfAci,
            selfE164 = selfE164
        ) ?: return null

        return TimerUpdate(
            threadKey = threadKey,
            seconds = (dataMessage.expireTimer ?: 0).toLong(),
            version = dataMessage.expireTimerVersion ?: 0,
            setBy = if (!isExpirationUpdate(dataMessage)) null
                else if (outgoing) selfAci else metadata.sourceServiceId.toString(),
            sentAt = dataMessage.timestamp ?: 0L
        )
    }

    /**
     * Whether this message is a change to the conversation's disappearing-messages timer.
     *
     * The sender sets `EXPIRATION_TIMER_UPDATE` and only that flag when the timer changes;
     * everything else is a message, however little it carries. Signal tests the same flag in
     * the same place (`SignalServiceProtoUtil.isExpirationUpdate`).
     */
    internal fun isExpirationUpdate(dataMessage: DataMessage): Boolean {
        val flags = dataMessage.flags ?: return false
        return flags and DataMessage.Flags.EXPIRATION_TIMER_UPDATE.value != 0
    }

    /**
     * Who a message we sent from another device was sent *to*.
     *
     * Three places carry it and a client may populate any of them. The string field is the
     * old one; newer clients send the same value as raw bytes in `destinationServiceIdBinary`
     * and leave the string null. Reading only the string made a modern primary's transcript
     * look like it named nobody, so the thread key fell through to the destination *number* --
     * and a number is not a service id, so that thread could be read and never replied to.
     * Seen on a real account: one conversation split in two, the other person's messages
     * under their service id and our own side of it under their phone number, the second
     * thread refusing every send with "not a service id".
     *
     * The per-recipient delivery statuses are the last resort. A one-to-one send has exactly
     * one, naming the same person, and it survives in transcripts where both destination
     * fields are empty.
     */
    internal fun destinationServiceIdOf(sent: org.whispersystems.signalservice.internal.push.SyncMessage.Sent): String {
        fun parse(text: String?, binary: okio.ByteString?): String? {
            text?.takeIf { it.isNotBlank() }
                ?.let { org.signal.core.models.ServiceId.parseOrNull(it) }
                ?.let { return it.toString() }
            binary?.takeIf { it.size > 0 }
                ?.let { org.signal.core.models.ServiceId.parseOrNull(it) }
                ?.let { return it.toString() }
            return null
        }

        parse(sent.destinationServiceId, sent.destinationServiceIdBinary)?.let { return it }
        sent.unidentifiedStatus.forEach { status ->
            parse(status.destinationServiceId, status.destinationServiceIdBinary)?.let { return it }
        }
        return ""
    }

    /**
     * A `PROFILE_KEY_UPDATE`, which carries a key and nothing a person wrote.
     *
     * The flag rather than "has a profile key and no body": an ordinary message carries a
     * profile key too, which is how they are learned at all, so the absence of content is not
     * what distinguishes this one. `DataMessage.Flags.PROFILE_KEY_UPDATE` is.
     */
    internal fun isProfileKeyUpdate(m: DataMessage): Boolean {
        val flags = m.flags ?: return false
        return flags and DataMessage.Flags.PROFILE_KEY_UPDATE.value != 0
    }

    /**
     * Messages that are instructions rather than things anybody said.
     *
     * Signal folds each of these into the thing it refers to. Since this app draws neither
     * polls nor pinned messages, the honest answer is to file nothing at all rather than an
     * empty row -- a reader can act on neither, and only one of them looks like a fault.
     */
    private fun isNotAMessage(m: DataMessage): Boolean =
        m.pollVote != null || m.pollTerminate != null || m.pinMessage != null || m.unpinMessage != null

    /**
     * What to call a message this build cannot render.
     *
     * Every one of these is a real message somebody sent, and every one of them arrived here
     * as an empty bubble: no text, no attachment, nothing to say why. A short description is
     * the truth and is what Signal shows in its own notifications for the same content.
     *
     * The protocol-version check goes last, because it is the general case: a message from a
     * newer client using a feature that did not exist when this was built has no field here
     * to recognise, and saying so beats a blank.
     *
     * ⚠ The words come in as [Placeholders] rather than as resources because this object is
     * deliberately free of a Context -- that is what makes every rule in it testable. The app
     * fills them from strings.xml; the defaults are the same English.
     */
    /**
     * Whether a message [describe] has words for is something that happened rather than
     * something said: a call, a change to the group, a poll closing. Upstream's
     * `MessageRecord.isUpdate` counts `isCallLog`, `isGroupAction` and `isPollTerminate`, and
     * draws those rows centred with no bubble. A poll, a contact card, a payment is a message.
     */
    internal fun isEvent(m: DataMessage): Boolean =
        m.groupCallUpdate != null || m.groupV2 != null || m.pollTerminate != null

    internal fun describe(m: DataMessage, words: Placeholders = Placeholders()): String? = when {
        // ⚠ Before the group update below, which it would otherwise always lose to: every
        // message sent to a group carries the group's context, a call update included, so a
        // group call read as "Updated the group."
        m.groupCallUpdate != null -> words.groupCall
        // A group update: the group's context, a revision, and nothing a person typed. It is
        // how Signal says a group has been made or changed -- `PushGroupSendJob` sends exactly
        // this, and `GroupManagerV2.createGroup` sends it the moment a group exists, which is
        // the only notice the other members get. Revision zero is the group's first state, so
        // it is the creation; anything later is a change this app does not decode, and
        // upstream's own words for a change it cannot attribute are "Group updated".
        // Who did it is already on the bubble in a group thread, which is where upstream puts
        // the name in "X added you to the group."
        m.groupV2 != null ->
            if ((m.groupV2?.revision ?: 0) == 0) words.groupCreated else words.groupUpdated
        m.pollCreate != null ->
            m.pollCreate?.question?.takeIf { it.isNotBlank() } ?: words.poll
        m.pollTerminate != null -> words.pollEnded
        // Who it is, rather than that it is a card: the card itself is kept beside the message
        // as a vCard to open. See [ContactCards].
        m.contact.isNotEmpty() -> ContactCards.nameOf(m.contact.first())
            .takeIf { it.isNotBlank() }?.let(words::contactNamed) ?: words.contactCard
        m.payment != null -> words.payment
        m.giftBadge != null -> words.gift
        m.adminDelete != null -> null
        (m.requiredProtocolVersion ?: 0) > DataMessage.ProtocolVersion.CURRENT.value ->
            words.unsupported
        else -> null
    }

    /**
     * Puts the names back into a message that mentions people.
     *
     * ⚠ A mention is **not** in the text. Signal puts one `U+FFFC` object-replacement
     * character in the body per mention and names the person in a parallel `bodyRanges` entry.
     * A client that ignores those ranges therefore renders a message reading "\uFFFC did you
     * see this" -- a stray box where a name should be -- and every group message that mentions
     * anybody is corrupted in exactly that way. Nothing about it looks like a fault in the
     * code; it looks like the sender typed a strange character.
     *
     * Substituted here, on the way in, rather than at display time as Signal does it. Signal
     * keeps mentions in their own table and re-resolves them on every draw, so a contact
     * renamed later updates old messages; this stores what was known when the message arrived.
     * That is the honest trade for not having a mentions table: a name that was right at the
     * time, rather than a placeholder for ever.
     *
     * The same ranges also carry the text's styles, and writing a name in moves every style
     * after it; both are done together in [BodyStyles.apply], which returns the styles moved to
     * where their text now is.
     */
    private fun withMentions(
        body: String,
        ranges: List<org.whispersystems.signalservice.internal.push.BodyRange>,
        nameFor: (String) -> String?
    ): Pair<String, List<BodyStyles.Range>> {
        if (body.isEmpty() || ranges.isEmpty()) return body to emptyList()
        val mentions = ranges.mapNotNull { range ->
            // Both fields, as everywhere else on this rail: a modern client fills only the
            // binary one, and reading the string alone drops every mention it sends.
            val aci = org.signal.core.models.ServiceId
                .parseOrNull(range.mentionAci, range.mentionAciBinary)
                ?.toString()
                ?: return@mapNotNull null
            val start = range.start ?: return@mapNotNull null
            val length = range.length ?: return@mapNotNull null
            // A name if anybody has one, "Unknown" if nobody does, as Signal writes it. Never
            // the placeholder, and never any of the id: this goes inline in a sentence.
            val name = nameFor(aci)?.takeIf { it.isNotBlank() }
                ?: com.wanderwildwood.kotozute.signal.SignalName.unknown
            BodyStyles.Mention(start, length, "@$name")
        }
        // The same ranges carry text styles, with `style` set instead of a mention. See
        // [BodyStyles]: they are moved to match the names written in.
        val styles = ranges.mapNotNull { range ->
            val style = when (range.style) {
                org.whispersystems.signalservice.internal.push.BodyRange.Style.BOLD -> BodyStyles.Style.BOLD
                org.whispersystems.signalservice.internal.push.BodyRange.Style.ITALIC -> BodyStyles.Style.ITALIC
                org.whispersystems.signalservice.internal.push.BodyRange.Style.SPOILER -> BodyStyles.Style.SPOILER
                org.whispersystems.signalservice.internal.push.BodyRange.Style.STRIKETHROUGH -> BodyStyles.Style.STRIKETHROUGH
                org.whispersystems.signalservice.internal.push.BodyRange.Style.MONOSPACE -> BodyStyles.Style.MONOSPACE
                else -> null
            } ?: return@mapNotNull null
            val start = range.start ?: return@mapNotNull null
            val length = range.length ?: return@mapNotNull null
            BodyStyles.Range(start, length, style)
        }
        if (mentions.isEmpty() && styles.isEmpty()) return body to emptyList()
        return BodyStyles.apply(body, mentions, styles)
    }

    /**
     * Which conversation a message belongs to.
     *
     * Extracted from the protobuf handling because every rule in it was arrived at by
     * something going wrong once, and because none of them need a protobuf, a network or a
     * native library to state -- so they can be tested, which the rest of this file cannot be
     * (deriving a group id calls into zkgroup).
     *
     * @return the thread key, or null when there is nothing to hang a thread on.
     */
    internal fun threadKeyFor(
        outgoing: Boolean,
        counterpartUuid: String,
        counterpartNumber: String,
        groupId: String,
        selfAci: String?,
        selfE164: String?
    ): String? {
        if (groupId.isNotBlank()) return "group:$groupId"

        // Note to Self, by whichever identifier the envelope happens to carry.
        //
        // The bridge only had to handle the destination being absent entirely, because that
        // is what signal-cli reports. The raw protobuf is not so tidy: a note to self arrives
        // with the destination **populated with our own number**, so testing for absence
        // alone filed it under `direct:+1555...` while the bridge filed the same conversation
        // under `direct:<aci>` -- two threads for one conversation. Measured, not
        // hypothetical.
        //
        // **Both** halves must be checked. Testing the uuid alone filed a message sent to a
        // real person as Note to Self whenever only their number was known -- which happens
        // for a recipient not yet resolved to an ACI -- and a reply in that thread then went
        // to yourself.
        val isSelf = (counterpartUuid.isNotBlank() && counterpartUuid == selfAci) ||
            (counterpartNumber.isNotBlank() && counterpartNumber == selfE164)
        val isAbsent = counterpartUuid.isBlank() && counterpartNumber.isBlank()
        if (outgoing && (isAbsent || isSelf)) {
            val self = selfAci.orEmpty().ifBlank { counterpartUuid }
            return if (self.isBlank()) null else "direct:$self"
        }

        val id = counterpartUuid.ifBlank { counterpartNumber }
        return if (id.isBlank()) null else "direct:$id"
    }

    /**
     * The identity of a message: its author and its timestamp.
     *
     * Stable across the several notifications one message produces, and across a re-import --
     * which is what keeps a redelivered envelope from becoming a second copy in the thread.
     */
    /** One row per group call, whoever's update arrives. */
    internal fun groupCallIdFor(groupId: String, eraId: String): String = "groupcall:$groupId:$eraId"

    /**
     * The conversation a missing-message note goes in: the one the message itself would have
     * gone in, by the same rule as [normalize].
     *
     * [sentTo] is set only for our own message synced from another device -- who it was sent
     * to, blank for a group or Note to Self -- and then the note is outgoing and filed by its
     * destination. Otherwise it is [sender]'s message, in their conversation or [groupId].
     */
    internal fun noteThreadKey(
        sender: String,
        groupId: String,
        sentTo: String?,
        sentToNumber: String,
        selfAci: String?,
        selfE164: String?
    ): String? = threadKeyFor(
        outgoing = sentTo != null,
        counterpartUuid = sentTo ?: sender,
        counterpartNumber = if (sentTo != null) sentToNumber else "",
        groupId = groupId,
        selfAci = selfAci,
        selfE164 = selfE164
    )

    /**
     * Whether a row already holds a later version of a message than the one arriving: an edit
     * has set its text and what arrives is the original, or an earlier edit. Then the row's
     * text stays. [revisionTs] is when the edit that set a row's text was sent, 0 for none.
     *
     * Out of order is ordinary: an edit can arrive before its message (a kept copy processed
     * hours late, a batch read newest first). Upstream applies an edit only to a message it
     * already has and holds it otherwise (`EditMessageProcessor`, `EarlyMessageCache`); here an
     * early edit makes the row, so the message arriving after it must not take the text back.
     */
    /**
     * How long after sending somebody may withdraw a message for everyone: Signal's day plus a
     * day for delivery (`MessageConstraintsUtil.isValidRemoteDeleteReceive`).
     */
    internal val WITHDRAWAL_WINDOW_MS = java.util.concurrent.TimeUnit.DAYS.toMillis(2)

    internal fun keepsLaterEdit(existingRevisionTs: Long, arrivingRevisionTs: Long): Boolean =
        arrivingRevisionTs < existingRevisionTs

    internal fun messageIdFor(authorUuid: String, authorNumber: String, timestamp: Long): String =
        "${authorUuid.ifBlank { authorNumber }}:$timestamp"

    /**
     * The group's id, derived the way signal-cli derives it.
     *
     * **Not the master key.** The wire carries a master key; the id is what you get by
     * deriving secret params from it and taking the public group identifier. Base64 of the
     * master key would be a perfectly stable, perfectly wrong thread key -- the bridge files
     * the same group under the derived id, so the two rails would split every group
     * conversation into two threads, exactly as they briefly did for Note to Self.
     *
     * Standard base64, not URL-safe and not unpadded, because that is what signal-cli's
     * `GroupId.toBase64()` produces and the thread key has to match it character for
     * character.
     */
    private fun groupIdOf(dataMessage: DataMessage): String {
        val masterKeyBytes = dataMessage.groupV2?.masterKey?.toByteArray() ?: return ""
        return runCatching {
            val masterKey = org.signal.libsignal.zkgroup.groups.GroupMasterKey(masterKeyBytes)
            val identifier = org.signal.libsignal.zkgroup.groups.GroupSecretParams
                .deriveFromMasterKey(masterKey)
                .publicParams
                .groupIdentifier
                .serialize()
            // java.util's encoder is the same bytes as android.util's NO_WRAP (standard
            // alphabet, padded) and also runs off a device, where android.util's threw and
            // every group id came out blank under test.
            java.util.Base64.getEncoder().encodeToString(identifier)
        }.getOrElse {
            // A group whose id cannot be derived has nothing to hang a thread on, and
            // guessing one would file the message in a thread nothing else will ever match.
            ""
        }
    }

    /**
     * Whether this attachment is something somebody said rather than a file they picked.
     *
     * Shared with [SignalReceiver], which builds the same record after downloading, so the
     * two cannot come to different answers about the same message.
     */
    internal fun isVoiceNote(flags: Int?): Boolean =
        ((flags ?: 0) and VOICE_MESSAGE_FLAG) != 0

    /**
     * Whether the sender marked this attachment as a GIF.
     *
     * ⚠ Signal's GIFs are rarely `image/gif`. What its keyboard sends is a short silent
     * **MP4** with this flag set, which upstream plays looping in the bubble; without the
     * flag it is indistinguishable from a video. Masked, as upstream does at
     * `AttachmentPointerUtil:42`.
     */
    internal fun isGif(flags: Int?): Boolean =
        ((flags ?: 0) and GIF_FLAG) != 0

    /**
     * Attachment *metadata* only, and only as a floor.
     *
     * ⚠ Not the last word on an attachment. `SignalReceiver.withAttachments` runs after this
     * and replaces what is written here with the real download, setting `pending` to whether
     * the fetch actually failed. This stands for the paths that do not go through it -- an
     * import reading bytes it already holds, and a message whose attachments were skipped --
     * so the row can still say a picture exists rather than silently losing it.
     *
     * (This comment used to say nothing downloaded attachments at all, which stopped being
     * true and then misled a reading of this file.)
     *
     * A view-once attachment is recorded like any other, because it has to be fetched to be
     * opened at all; what keeps Signal's promise is that only the viewer can read it, once.
     */
    private fun attachmentsJson(dataMessage: DataMessage, viewOnce: Boolean): String {
        if (dataMessage.attachments.isEmpty()) return ""
        val array = JSONArray()
        dataMessage.attachments.forEach { pointer ->
            array.put(
                JSONObject()
                    .put("id", pointer.cdnKey.orEmpty())
                    .put("type", pointer.contentType.orEmpty())
                    .put("filename", pointer.fileName.orEmpty())
                    .put("size", pointer.size ?: 0)
                    // ⚠ A bitfield, not a boolean. `AttachmentPointer.flags` carries
                    // VOICE_MESSAGE (1), BORDERLESS (2) and GIF (8) together, so it is
                    // masked rather than compared -- upstream does exactly this in
                    // `AttachmentPointerUtil:40`. Reading it as `flags == 1` would drop the
                    // flag on any client that also set another one.
                    .put("voice", isVoiceNote(pointer.flags))
                    .put("gif", isGif(pointer.flags))
                    // Not fetched. The UI can draw a row that says so rather than pretending.
                    .put("pending", true)
            )
        }
        return array.toString()
    }
}

/** A binary service id as the text form the rest of the app stores. */
private object ServiceIdText {
    fun of(bytes: okio.ByteString): String =
        org.signal.core.models.ServiceId.parseOrNull(bytes.toByteArray())?.toString().orEmpty()
}
