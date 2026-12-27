/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.migration

import android.annotation.SuppressLint
import com.wanderwildwood.kotozute.extensions.map
import com.wanderwildwood.kotozute.mapper.CursorToContactImpl
import com.wanderwildwood.kotozute.util.Preferences
import io.realm.DynamicRealm
import io.realm.DynamicRealmObject
import io.realm.FieldAttribute
import io.realm.RealmList
import io.realm.RealmMigration
import io.realm.RealmObjectSchema
import io.realm.Sort
import timber.log.Timber
import javax.inject.Inject

class QkRealmMigration @Inject constructor(
    private val cursorToContact: CursorToContactImpl,
    private val prefs: Preferences
) : RealmMigration {

    companion object {
        const val SCHEMA_VERSION: Long = 41
    }

    @SuppressLint("ApplySharedPref")
    override fun migrate(realm: DynamicRealm, oldVersion: Long, newVersion: Long) {
        var version = oldVersion

        if (version == 0L) {
            realm.schema.get("MmsPart")
                ?.removeField("image")

            version++
        }

        if (version == 1L) {
            realm.schema.get("Message")
                ?.addField("subId", Int::class.java)

            version++
        }

        if (version == 2L) {
            realm.schema.get("Conversation")
                ?.addField("name", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 3L) {
            realm.schema.create("ScheduledMessage")
                .addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("date", Long::class.java, FieldAttribute.REQUIRED)
                .addField("subId", Long::class.java, FieldAttribute.REQUIRED)
                .addRealmListField("recipients", String::class.java)
                .addField("sendAsGroup", Boolean::class.java, FieldAttribute.REQUIRED)
                .addField("body", String::class.java, FieldAttribute.REQUIRED)
                .addRealmListField("attachments", String::class.java)

            version++
        }

        if (version == 4L) {
            realm.schema.get("Conversation")
                ?.addField("pinned", Boolean::class.java, FieldAttribute.REQUIRED, FieldAttribute.INDEXED)

            version++
        }

        if (version == 5L) {
            realm.schema.create("BlockedNumber")
                .addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("address", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 6L) {
            realm.schema.get("Conversation")
                ?.addField("blockingClient", Integer::class.java)
                ?.addField("blockReason", String::class.java)

            realm.schema.get("MmsPart")
                ?.addField("seq", Integer::class.java, FieldAttribute.REQUIRED)
                ?.addField("name", String::class.java)

            version++
        }

        if (version == 7L) {
            realm.schema.get("Conversation")
                ?.addRealmObjectField("lastMessage", realm.schema.get("Message"))
                ?.removeField("count")
                ?.removeField("date")
                ?.removeField("snippet")
                ?.removeField("read")
                ?.removeField("me")

            val conversations = realm.where("Conversation")
                .findAll()

            val messages = realm.where("Message")
                .sort("date", Sort.DESCENDING)
                .distinct("threadId")
                .findAll()
                .associateBy { message -> message.getLong("threadId") }

            conversations.forEach { conversation ->
                conversation.setObject("lastMessage", messages[conversation.getLong("id")])
            }

            version++
        }

        if (version == 8L) {
            // Delete this data since we'll need to repopulate it with its new primaryKey
            realm.delete("PhoneNumber")

            realm.schema.create("ContactGroup")
                .addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("title", String::class.java, FieldAttribute.REQUIRED)
                .addRealmListField("contacts", realm.schema.get("Contact"))

            realm.schema.get("PhoneNumber")
                ?.addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                ?.addField("accountType", String::class.java)
                ?.addField("isDefault", Boolean::class.java, FieldAttribute.REQUIRED)

            val phoneNumbers = cursorToContact.getContactsCursor()
                ?.map(cursorToContact::map)
                ?.distinctBy { contact -> contact.numbers.firstOrNull()?.id } // Each row has only one number
                ?.groupBy { contact -> contact.lookupKey }
                ?: mapOf()

            realm.schema.get("Contact")
                ?.addField("starred", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.addField("photoUri", String::class.java)
                ?.transform { realmContact ->
                    val numbers = RealmList<DynamicRealmObject>()
                    phoneNumbers[realmContact.get("lookupKey")]
                        ?.flatMap { contact -> contact.numbers }
                        ?.map { number ->
                            realm.createObject("PhoneNumber", number.id).apply {
                                setString("accountType", number.accountType)
                                setString("address", number.address)
                                setString("type", number.type)
                            }
                        }
                        ?.let(numbers::addAll)

                    val photoUri = phoneNumbers[realmContact.get("lookupKey")]
                        ?.firstOrNull { number -> number.photoUri != null }
                        ?.photoUri

                    realmContact.setList("numbers", numbers)
                    realmContact.setString("photoUri", photoUri)
                }

            // Migrate conversation themes
            val recipients = mutableMapOf<Long, Int>() // Map of recipientId:theme
            realm.where("Conversation").findAll().forEach { conversation ->
                val pref = prefs.theme(conversation.getLong("id"))
                if (pref.isSet) {
                    conversation.getList("recipients").forEach { recipient ->
                        recipients[recipient.getLong("id")] = pref.get()
                    }

                    pref.delete()
                }
            }

            recipients.forEach { (recipientId, theme) ->
                prefs.theme(recipientId).set(theme)
            }

            version++
        }

        if (version == 9L) {
            val migrateNotificationAction = { pref: Int ->
                when (pref) {
                    1 -> Preferences.NOTIFICATION_ACTION_READ
                    2 -> Preferences.NOTIFICATION_ACTION_REPLY
                    3 -> Preferences.NOTIFICATION_ACTION_CALL
                    4 -> Preferences.NOTIFICATION_ACTION_DELETE
                    else -> pref
                }
            }

            val migrateSwipeAction = { pref: Int ->
                when (pref) {
                    2 -> Preferences.SWIPE_ACTION_DELETE
                    3 -> Preferences.SWIPE_ACTION_CALL
                    4 -> Preferences.SWIPE_ACTION_READ
                    5 -> Preferences.SWIPE_ACTION_UNREAD
                    else -> pref
                }
            }

            if (prefs.notifAction1.isSet) prefs.notifAction1.set(migrateNotificationAction(prefs.notifAction1.get()))
            if (prefs.notifAction2.isSet) prefs.notifAction2.set(migrateNotificationAction(prefs.notifAction2.get()))
            if (prefs.notifAction3.isSet) prefs.notifAction3.set(migrateNotificationAction(prefs.notifAction3.get()))
            if (prefs.swipeLeft.isSet) prefs.swipeLeft.set(migrateSwipeAction(prefs.swipeLeft.get()))
            if (prefs.swipeRight.isSet) prefs.swipeRight.set(migrateSwipeAction(prefs.swipeRight.get()))

            version++
        }

        if (version == 10L) {
            realm.schema.get("MmsPart")
                ?.addField("messageId", Long::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)
                ?.transform { part ->
                    val messageId = part.linkingObjects("Message", "parts").firstOrNull()?.getLong("contentId") ?: 0
                    part.setLong("messageId", messageId)
                }

            version++
        }
        if (version == 11L) {
            realm.schema.get("ScheduledMessage")
                ?.addField("conversationId", Long::class.java, FieldAttribute.REQUIRED)
            // Because there was never any property associated with which conversation/recipients a scheduled message was for,
            // we can't update this field on a realm migration. It will be set to a default of 0

            realm.schema.create("MessageContentFilter")
                .addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("value", String::class.java, FieldAttribute.REQUIRED)
                .addField("caseSensitive", Boolean::class.java, FieldAttribute.REQUIRED)
                .addField("isRegex", Boolean::class.java, FieldAttribute.REQUIRED)
                .addField("includeContacts", Boolean::class.java, FieldAttribute.REQUIRED)

            realm.schema.get("Conversation")
                ?.addField("sendAsGroup", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.transform { conversation ->
                    conversation.setBoolean(
                        "sendAsGroup",
                        (conversation.getList("recipients").size > 1)
                    )
                }

            realm.schema.get("Message")
                ?.addField("sendAsGroup", Boolean::class.java, FieldAttribute.REQUIRED)


            version++
        }

        if (version == 12L) {
            realm.schema.get("Conversation")
                ?.addField("draftDate", Long::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 13L) {
            val emojiReactionTable = realm.schema.create("EmojiReaction")
                .addField("id", Long::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("reactionMessageId", Long::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)
                .addField("senderAddress", String::class.java, FieldAttribute.REQUIRED)
                .addField("emoji", String::class.java, FieldAttribute.REQUIRED)
                .addField("originalMessageText", String::class.java, FieldAttribute.REQUIRED)
                .addField("threadId", Long::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)

            realm.schema.get("Message")
                ?.addField("isEmojiReaction", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.addRealmListField("emojiReactions", emojiReactionTable)
                ?.transform { msg ->
                    msg.setBoolean("isEmojiReaction", false)
                }

            realm.schema.create("EmojiSyncNeeded")
                .addField("createdAt", Long::class.java, FieldAttribute.REQUIRED)

            realm.createObject("EmojiSyncNeeded")

            version++
        }

        if (version == 14L) {
            // Read/delivery answers from the far end. Existing rows default to false: the
            // M-Read-Orig.ind and M-Delivery.ind PDUs that would have set them were never
            // read, so there is nothing to back-fill from.
            realm.schema.get("Message")
                ?.addField("mmsDelivered", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.addField("mmsReadByRecipient", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.transform { msg ->
                    msg.setBoolean("mmsDelivered", false)
                    msg.setBoolean("mmsReadByRecipient", false)
                }

            version++
        }

        if (version == 15L) {
            // Signal lives in its own tables. Putting it in Message/Conversation would
            // hand it to removeOldMessages(), which empties both on every full sync.
            realm.schema.create("SignalMessage")
                .addField("id", String::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("seq", Long::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)
                .addField("threadKey", String::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)
                .addField("date", Long::class.java, FieldAttribute.INDEXED, FieldAttribute.REQUIRED)
                .addField("senderUuid", String::class.java, FieldAttribute.REQUIRED)
                .addField("senderNumber", String::class.java, FieldAttribute.REQUIRED)
                .addField("outgoing", Boolean::class.java, FieldAttribute.REQUIRED)
                .addField("body", String::class.java, FieldAttribute.REQUIRED)
                .addField("groupId", String::class.java, FieldAttribute.REQUIRED)
                .addField("quoteTs", Long::class.java, FieldAttribute.REQUIRED)
                .addField("read", Boolean::class.java, FieldAttribute.REQUIRED)
                .addField("source", String::class.java, FieldAttribute.REQUIRED)

            realm.schema.create("SignalThread")
                .addField("threadKey", String::class.java, FieldAttribute.PRIMARY_KEY, FieldAttribute.REQUIRED)
                .addField("kind", String::class.java, FieldAttribute.REQUIRED)
                .addField("title", String::class.java, FieldAttribute.REQUIRED)
                .addField("counterpartUuid", String::class.java, FieldAttribute.REQUIRED)
                .addField("counterpartNumber", String::class.java, FieldAttribute.REQUIRED)
                .addField("lastTs", Long::class.java, FieldAttribute.REQUIRED)
                .addField("unread", Int::class.java, FieldAttribute.REQUIRED)
                .addField("archived", Boolean::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 16L) {
            // Attachment metadata from the bridge. Existing rows get "": they were stored
            // before the client read the field, and the bridge still holds the originals.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("attachments") }
                ?.addField("attachments", String::class.java, FieldAttribute.REQUIRED)
                ?.transform { msg -> msg.setString("attachments", "") }

            version++
        }

        if (version == 17L) {
            // Existing rows start blank and fill on the next message or sync; there is
            // nothing to back-fill them from without reading every message here.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("snippet") }
                ?.addField("snippet", String::class.java, FieldAttribute.REQUIRED)
                ?.addIfAbsent("snippetOutgoing", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.transform { t ->
                    t.setString("snippet", "")
                    t.setBoolean("snippetOutgoing", false)
                }

            version++
        }

        if (version == 18L) {
            // Per-thread settings the SMS side has had all along. Defaults keep every
            // existing thread exactly as it behaves today: not pinned, not muted.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("pinned") }
                ?.addField("pinned", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.addIfAbsent("muted", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.transform { t ->
                    t.setBoolean("pinned", false)
                    t.setBoolean("muted", false)
                }

            version++
        }

        if (version == 19L) {
            // Disappearing messages. Existing rows default to "never expires", which is what
            // they have been all along -- there is nothing to back-fill them from, and the
            // bridge has already deleted its own copies, so their deadlines are unknowable.
            // Only messages arriving from here on can be honoured.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("expiresAt") }
                ?.addField("expiresAt", Long::class.java, FieldAttribute.REQUIRED)
                ?.addIfAbsent("expiresInSeconds", Long::class.java, FieldAttribute.REQUIRED)
                ?.addIfAbsent("viewOnce", Boolean::class.java, FieldAttribute.REQUIRED)
                ?.addIndexIfAbsent("expiresAt")
                ?.transform { m ->
                    m.setLong("expiresAt", 0)
                    m.setLong("expiresInSeconds", 0)
                    m.setBoolean("viewOnce", false)
                }

            version++
        }

        if (version == 20L) {
            // Reactions on a Signal message. Existing rows have none: the bridge discarded
            // every reaction it was ever sent, so there is no history to back-fill from --
            // only what arrives from here on.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("reactions") }
                ?.addField("reactions", String::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setString("reactions", "") }

            version++
        }

        if (version == 21L) {
            // Which rail a scheduled message goes out on. Every existing row is SMS, which
            // is what an empty key means, so there is nothing to decide per row.
            realm.schema.get("ScheduledMessage")
                ?.takeIf { !it.hasField("signalThreadKey") }
                ?.addField("signalThreadKey", String::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setString("signalThreadKey", "") }

            version++
        }

        if (version == 22L) {
            // When a message we sent reached the other end, and when it was read there.
            //
            // Zero on every existing row, and it has to be: a receipt is a live notification
            // and is not stored anywhere to back-fill from. The bridge discarded them, so the
            // history genuinely does not exist -- an older message will simply never show a
            // tick, which is truthful rather than a guess.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("deliveredAt") }
                ?.addField("deliveredAt", Long::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setLong("deliveredAt", 0) }
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("readAt") }
                ?.addField("readAt", Long::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setLong("readAt", 0) }

            version++
        }

        if (version == 23L) {
            // The group's master key, on messages that arrive over the device's own
            // connection. Null on every existing row and on everything the bridge delivered:
            // the bridge resolved groups on its own side and never sent the key, so there is
            // nothing to back-fill and a bridge-era group thread simply cannot be sent to
            // until a message arrives on the new rail.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("groupMasterKey") }
                ?.addField("groupMasterKey", ByteArray::class.java)

            version++
        }

        if (version == 24L) {
            // The conversation's disappearing-messages timer, which was never stored at all.
            // Zero on every existing row, which is also what every message this phone has ever
            // sent effectively claimed -- so nothing is being rewritten, only made able to
            // change. The real timer arrives with the next timer update or group fetch.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("expiresInSeconds") }
                ?.addField("expiresInSeconds", Long::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setLong("expiresInSeconds", 0) }
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("expireTimerVersion") }
                ?.addField("expireTimerVersion", Int::class.java, FieldAttribute.REQUIRED)
                ?.transform { m -> m.setInt("expireTimerVersion", 0) }

            version++
        }

        if (version == 25L) {
            // Where a group's master key belongs: on the group's own thread, one per group,
            // as Signal keeps it on the group record. It was only ever on message rows, so a
            // group whose messages had all gone could no longer be written to. Null on every
            // existing row; the next message in a group backfills it.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("groupMasterKey") }
                ?.addField("groupMasterKey", ByteArray::class.java)

            version++
        }

        if (version == 26L) {
            // SignalMessage.seq goes. It was the bridge's cursor -- a sync asked for
            // everything after the highest seq held -- and this device's own connection has
            // no such number, because the server's queue is drained and acked rather than
            // paged. So every writer set zero, no query ever mentioned it, and the store has
            // been maintaining an index over a constant on every message it holds.
            //
            // Dropping a column loses nothing here: the only value in it is zero. ⚠ MmsPart
            // has a seq of its own -- the MMS part sequence, which is live -- and is not this.
            // Says which branch it took. A step that removes a column reports nothing when the
            // column was already absent, so "migration succeeded" alone cannot tell a deletion
            // from a no-op -- and this one runs against the store holding the only copy of the
            // Signal history, where the difference is the whole point of the step.
            val had = realm.schema.get("SignalMessage")?.hasField("seq")
            realm.schema.get("SignalMessage")
                ?.removeIfPresent("seq")
            Timber.d("SignalMessage.seq: ${if (had == true) "removed" else "not present ($had)"}")

            version++
        }

        if (version == 27L) {
            // Where our own message is on its way out. Every existing row went out before it
            // was written, so every existing row is sent: zero, the default.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("sendState") }
                ?.addField("sendState", Int::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 28L) {
            // Marked unread, as the account's records say. No conversation is marked yet.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("markedUnreadAt") }
                ?.addField("markedUnreadAt", Long::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 29L) {
            // The latest edit's timestamp. Nothing has been recorded as edited yet.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("revisionTs") }
                ?.addField("revisionTs", Long::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 30L) {
            // The body's text styles. Nothing before this kept them.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("styles") }
                ?.addField("styles", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 31L) {
            // Whether a Signal conversation is a message request still waiting on an answer.
            // Every conversation there already is starts answered: a request is only ever
            // made by a new conversation arriving, never guessed for an old one.
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("request") }
                ?.addField("request", Boolean::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 32L) {
            // Earlier versions of an edited message. Nothing before this kept them.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("revisions") }
                ?.addField("revisions", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 33L) {
            // A message pinned in its conversation: when, and until when.
            realm.schema.get("SignalMessage")?.let { m ->
                if (!m.hasField("pinnedAt")) m.addField("pinnedAt", Long::class.java, FieldAttribute.REQUIRED)
                if (!m.hasField("pinnedUntil")) m.addField("pinnedUntil", Long::class.java, FieldAttribute.REQUIRED)
            }

            version++
        }

        if (version == 34L) {
            // A poll and its votes, beside the message that asks it.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("poll") }
                ?.addField("poll", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 35L) {
            // When a view-once picture or voice message of ours was opened. See viewedAt.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("viewedAt") }
                ?.addField("viewedAt", Long::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 36L) {
            // A line saying what changed, drawn centred rather than as a bubble. See update.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("update") }
                ?.addField("update", Boolean::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 37L) {
            // Calls and the identity/profile notices already here are marked as update rows,
            // because their ids say for certain what they are. Timer and group lines are not:
            // nothing on them says which were lines, and a guess from their wording could turn
            // somebody's own words into a centred notice. A step of its own because 37 reached
            // a phone as a test build before these rows were marked.
            listOf("call:", "groupcall:", "local:").forEach { prefix ->
                realm.where("SignalMessage").beginsWith("id", prefix).findAll()
                    .forEach { it.setBoolean("update", true) }
            }

            version++
        }

        if (version == 38L) {
            // Why one of our own messages did not go. See sendFailure.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("sendFailure") }
                ?.addField("sendFailure", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 39L) {
            // When a conversation was put in Deleted, 0 for none. See DeletedFolder. Every
            // conversation already here starts at 0: nothing is in Deleted until someone deletes.
            realm.schema.get("Conversation")
                ?.takeIf { !it.hasField("deletedAt") }
                ?.addField("deletedAt", Long::class.java, FieldAttribute.REQUIRED)
            realm.schema.get("SignalThread")
                ?.takeIf { !it.hasField("deletedAt") }
                ?.addField("deletedAt", Long::class.java, FieldAttribute.REQUIRED)

            version++
        }

        if (version == 40L) {
            // The group a private reply's quoted message is in. See quoteGroupId.
            realm.schema.get("SignalMessage")
                ?.takeIf { !it.hasField("quoteGroupId") }
                ?.addField("quoteGroupId", String::class.java, FieldAttribute.REQUIRED)

            version++
        }

        check(version >= SCHEMA_VERSION) {
            "Migration from v$oldVersion to v$newVersion failed at v$version"
        }

        // throw an exception if migration failed
        check(version >= newVersion) {
            "Realm migration from v$oldVersion to v$newVersion after v$version"
        }

        // else
        Timber.d("Realm migration from v$oldVersion to v$newVersion succeeded")
    }

    /**
     * Add a field only if the table does not already have it.
     *
     * Realm builds a NEW realm's tables from the model classes, not by replaying the
     * migration chain, so a clean install of a build that shipped at schema 16 gets a
     * version-16 file whose tables already carry every column the models declared at that
     * commit. Upgrading that phone then runs step 16 against a table that already has the
     * column, and addField throws -- so the app dies at launch, on every launch, with no
     * way out but clearing its data. This branch shipped at 16, 17 and 18 on the way to
     * 20, so three of these steps can be entered against tables that already match.
     */
    private fun RealmObjectSchema.addIfAbsent(
        name: String,
        type: Class<*>,
        vararg attributes: FieldAttribute
    ): RealmObjectSchema = if (hasField(name)) this else addField(name, type, *attributes)

    /** Same reasoning as addIfAbsent: a fresh realm already carries the index. */
    private fun RealmObjectSchema.addIndexIfAbsent(name: String): RealmObjectSchema =
        if (!hasField(name) || hasIndex(name)) this else addIndex(name)

    /**
     * Remove a field only if the table still has it.
     *
     * The mirror of addIfAbsent, and defensive for the same reason: a realm's tables are
     * built from the model classes, not by replaying this chain, so which columns a file
     * carries depends on the commit that created it rather than on the step about to run.
     * removeField throws on a field that is not there, and dying at launch is the one
     * failure a migration must not have.
     */
    private fun RealmObjectSchema.removeIfPresent(name: String): RealmObjectSchema =
        if (hasField(name)) removeField(name) else this

}
