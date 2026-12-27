package com.wanderwildwood.kotozute.signalstore

import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.push.DistributionId
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * What a group send knows about a group without asking the server, and the rules for when it
 * has to ask anyway, for when our sender key is rotated, and for who goes by sender key.
 *
 * The rules are upstream's, from `GroupSendUtil.sendMessage`, `GroupTable.update` and
 * `SenderKeyUtil`; each is named where it is used. They are here, apart from the SQL in
 * [GroupSendStateStore] and the sending in [SignalSender], so they can be tested without a
 * database or a network.
 */
internal object GroupSendState {

    /**
     * How old our sender key for a group may get before it is replaced: upstream's
     * `RemoteConfig.senderKeyMaxAge`, whose default is fourteen days (capped at ninety). This
     * app has no remote config, so the default is the value.
     */
    val SENDER_KEY_MAX_AGE_MS = TimeUnit.DAYS.toMillis(14)

    /**
     * Endorsements are refreshed when they expire within this: upstream's
     * `groupSendEndorsementExpiration - TimeUnit.HOURS.toMillis(2) < System.currentTimeMillis()`.
     */
    val ENDORSEMENT_MARGIN_MS = TimeUnit.HOURS.toMillis(2)

    /**
     * The fewest sender-key-capable members a send needs to go by sender key: upstream's 2
     * (`GroupSendUtil.sendMessage`). Only a test build made with `-PsenderKeyMinTargets=1`
     * has another value; see data/build.gradle.
     */
    val MIN_SENDER_KEY_TARGETS: Int = com.wanderwildwood.kotozute.data.BuildConfig.SENDER_KEY_MIN_TARGETS

    /** One group as the last fetch left it. Service ids are the canonical strings. */
    data class Stored(
        /** The group's public identifier, hex. See [ProtocolStoreSchema.GROUP_SEND_STATE]. */
        val groupId: String,
        val masterKey: ByteArray,
        val distributionId: DistributionId,
        val revision: Int,
        /** Members by ACI, this account included, as the group's state lists them. */
        val members: List<String>,
        val admins: Set<String>,
        val announcementOnly: Boolean,
        val isMember: Boolean,
        val stale: Boolean,
        /** 0 when there are none. */
        val endorsementsExpireAt: Long,
        /** Serialized `GroupSendEndorsement` by member ACI. */
        val endorsements: Map<String, ByteArray>,
        /**
         * The newest revision anything has named for this group: a message, a sync transcript
         * from our own devices, a change made here. Ahead of [revision] means [members] are out
         * of date. See [ProtocolStoreSchema.GROUP_SEND_STATE].
         */
        val seenRevision: Int = 0,
        /** An administrator has ended the group. For good: nothing is sent to it or taken from it. */
        val ended: Boolean = false
    ) {
        /** Whether the kept members are known to be out of date. */
        val behind: Boolean get() = stale || seenRevision > revision
    }

    /**
     * Whether a fetch that answered with [fetchedRevision] may replace [kept]. Never backwards:
     * a slow fetch of an older revision finishing after a newer one was kept would bring back
     * whoever the newer one removed, marked fresh. Equal is allowed, for new endorsements.
     */
    fun mayReplace(kept: Stored?, fetchedRevision: Int): Boolean =
        kept == null || fetchedRevision >= kept.revision

    /**
     * Why this group has to be read from the server again before a send, or null when the
     * stored copy will do.
     *
     * Upstream's three endorsement checks (`GroupSendUtil.sendMessage`): no expiration set,
     * expired or expiring within two hours, or any member missing one. Plus the three that come
     * from this app keeping its copy outside a group table that is updated as changes arrive:
     * a newer revision has been seen ([Stored.seenRevision]), the last send was refused in a
     * way that says to read it again ([Stored.stale]), or the server last said we are not in
     * the group.
     */
    fun refreshReason(s: Stored, now: Long): String? = when {
        s.seenRevision > s.revision -> "a newer revision was seen"
        s.stale -> "the last send said to read it again"
        !s.isMember -> "the server last said this account was not in it"
        s.endorsementsExpireAt == 0L -> "no group send endorsements"
        s.endorsementsExpireAt - ENDORSEMENT_MARGIN_MS < now -> "the endorsements expire within two hours"
        s.members.any { it !in s.endorsements } -> "a member has no endorsement"
        else -> null
    }

    /**
     * [s] as a send may use it at [now]: with its endorsements dropped when they have already
     * expired, so the send goes as it does with none -- one by one, by access key, never with a
     * group send token the server will refuse. Null stays null.
     *
     * Upstream's `ed99ddf32a` ("Improve handling of expired/non-refreshable GSEs",
     * `GroupSendUtil.sendMessage`): when the endorsements could not be refreshed, it used to fall
     * back only when there were none at all (`expiration == 0`) and otherwise sent with what it
     * had, expired or not; now it falls back whenever they are expired
     * (`expiration <= System.currentTimeMillis()`). [forSend] sends with the kept copy when a
     * fetch could not be made, as upstream does, so the same check belongs here.
     */
    fun withoutExpiredEndorsements(s: Stored?, now: Long): Stored? =
        if (s != null && s.endorsementsExpireAt != 0L && s.endorsementsExpireAt <= now) {
            Timber.w("signal group send: the kept endorsements have expired and could not be refreshed; one by one")
            s.copy(endorsementsExpireAt = 0L, endorsements = emptyMap())
        } else {
            s
        }

    /**
     * The group a send goes by: [stored] when [refreshReason] finds nothing to refresh,
     * otherwise what a [fetch] leaves kept ([reload]). See `SignalStore.groupForSend`.
     *
     * A fetch that could not be made sends with the kept copy only when that copy's
     * membership is current -- not [Stored.behind], and this account a member -- so the fetch
     * was only for endorsements: upstream's "Unable to update group send endorsements, using
     * what we have" (`GroupSendUtil.sendMessage`), whose group table is already up to date at
     * that point. A copy known to be behind is refused as master refused every failed fetch,
     * [SendFailure.GroupUnreachable]: the message shows Not sent with its reason and can be
     * sent again. Never sent on members known to be out of date. Removed and ended are
     * refused. A group read but not kept is sent one by one, with nothing to send by.
     *
     * [legacyOnly] is the switch ([SenderKeySwitch]) turned on: the send before sender keys,
     * exactly. The group is read from the server for every send, whatever is kept, and sent to
     * as read; a read that cannot be made is refused, as it was.
     *
     * @throws com.wanderwildwood.kotozute.repository.SendRefused as the send used to.
     */
    fun forSend(
        masterKey: ByteArray,
        stored: Stored?,
        now: Long,
        fetch: () -> SignalGroups.Outcome,
        reload: () -> Stored?,
        legacyOnly: Boolean = false
    ): Stored {
        if (stored?.ended == true) {
            throw com.wanderwildwood.kotozute.repository.SendRefused(
                com.wanderwildwood.kotozute.repository.SendFailure.GroupEnded
            )
        }
        val why = when {
            legacyOnly -> "group messages are set to go one by one"
            stored == null -> "not kept yet"
            else -> refreshReason(stored, now)
        }
        if (stored != null && why == null) return stored
        Timber.i("signal group send: reading the group first (%s)", why)
        return when (val outcome = fetch()) {
            is SignalGroups.Outcome.Got -> if (legacyOnly) fetched(masterKey, outcome.group) else {
                // What the fetch kept, if it is what the fetch read (or newer). Writing it down
                // is best effort and can fail quietly, or be skipped for an older revision, and
                // then the row reloaded is the old one: the fetched members are used instead.
                val kept = reload()
                if (kept != null && kept.isMember && kept.revision >= outcome.group.revision) {
                    kept
                } else {
                    Timber.w(
                        "signal group send: the group read (revision %d) was not what is kept (%s); sending to the members read",
                        outcome.group.revision, kept?.revision
                    )
                    fetched(masterKey, outcome.group)
                }
            }
            SignalGroups.Outcome.NotAMember -> throw com.wanderwildwood.kotozute.repository.SendRefused(
                com.wanderwildwood.kotozute.repository.SendFailure.NotInGroup
            )
            SignalGroups.Outcome.Gone -> throw com.wanderwildwood.kotozute.repository.SendRefused(
                com.wanderwildwood.kotozute.repository.SendFailure.GroupEnded
            )
            is SignalGroups.Outcome.Unknown ->
                if (!legacyOnly && stored != null && stored.isMember && !stored.behind) {
                    Timber.w("signal group send: could not refresh the endorsements (%s); sending with the kept copy", outcome.why)
                    stored
                } else {
                    Timber.w("signal group send: could not read the group (%s); the kept members are not current, so not sent", outcome.why)
                    throw com.wanderwildwood.kotozute.repository.SendRefused(
                        com.wanderwildwood.kotozute.repository.SendFailure.GroupUnreachable
                    )
                }
        }
    }

    /**
     * Each group revision one received envelope names, by master key: a member's message, the
     * transcript of a message our own devices sent (a group change made on the primary among
     * them), and an edit of either. Upstream updates the group to every one of these before it
     * handles the message (`MessageContentProcessor.handleGv2PreProcessing`;
     * `SyncMessageProcessor.handleSynchronizeSentMessage`). A context with no master key or no
     * revision names nothing.
     */
    fun revisionsNamed(content: org.whispersystems.signalservice.internal.push.Content): List<Pair<ByteArray, Int>> =
        listOfNotNull(
            content.dataMessage?.groupV2,
            content.editMessage?.dataMessage?.groupV2,
            content.syncMessage?.sent?.message?.groupV2,
            content.syncMessage?.sent?.editMessage?.dataMessage?.groupV2
        ).mapNotNull { group ->
            val master = group.masterKey?.toByteArray()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val revision = group.revision ?: return@mapNotNull null
            master to revision
        }

    /**
     * One send's group: [group] says whom to send to; [route] is what the send goes by, null
     * for one by one (the switch on). Decided once per send, so the switch cannot change
     * between the two.
     */
    class Plan(val group: Stored, val route: Stored?) {
        val members: List<String> get() = group.members
        val admins: Set<String> get() = group.admins
        val announcementOnly: Boolean get() = group.announcementOnly
        val revision: Int get() = group.revision
    }

    /**
     * A group as a fetch read it, with nothing to send by sender key: no endorsements, so
     * [split] sends everybody one by one.
     */
    internal fun fetched(masterKey: ByteArray, g: SignalGroups.Group): Stored = Stored(
        groupId = "", masterKey = masterKey, distributionId = DistributionId.create(),
        revision = g.revision, members = g.members, admins = g.admins,
        announcementOnly = g.announcementOnly, isMember = true, stale = false,
        endorsementsExpireAt = 0L, endorsements = emptyMap(), seenRevision = g.revision
    )

    /**
     * Whether the group a send decided by ([decided]) is still the kept one once the send holds
     * the group's lock: same distribution id and revision, still a member, not behind. Anything
     * else and the key is not handed to anybody on [decided]'s members.
     */
    fun stillCurrent(decided: Stored, current: Stored?): Boolean =
        current != null &&
            current.distributionId == decided.distributionId &&
            current.revision == decided.revision &&
            current.isMember &&
            !current.behind

    /**
     * Whether a message may be sent again, with our key, to [requester] who could not read it:
     * only to a member of the group as it now stands. A copy [Stored.behind], or one that says
     * we have left, does not say who that is, so it refuses.
     */
    fun mayResendTo(state: Stored, requester: String): Boolean =
        !state.behind && state.isMember && requester in state.members

    /** Whether our key is old enough to replace. Upstream's check in `GroupSendUtil`. */
    fun keyTooOld(createdAt: Long, now: Long): Boolean =
        createdAt != -1L && now - createdAt > SENDER_KEY_MAX_AGE_MS

    /**
     * Who left between two states of a group. Upstream rotates our key when this is not empty
     * (`GroupTable.update`: "members were removed from group ... Rotating the DistributionId"),
     * so somebody who has left cannot read what is sent after they go.
     */
    fun removed(before: List<String>, after: List<String>): Set<String> = before.toSet() - after.toSet()

    /** How one send is split: by sender key, and one by one. */
    data class Split(
        val senderKey: List<ServiceId>,
        val legacy: List<ServiceId>,
        val why: String,
        /**
         * Why anybody goes one by one, as a short machine reason for [GroupRouteLedger] (no
         * counts, names or numbers); blank when nobody does.
         */
        val fallback: String = ""
    )

    /**
     * Upstream's choice of sender-key and legacy targets, from `GroupSendUtil.sendMessage`:
     *
     * - no stored state (or the switch forcing the old way) -- everybody legacy;
     * - no usable endorsements -- everybody legacy ("No group send endorsements, using legacy");
     * - otherwise a target goes by sender key when it has an endorsement, is an ACI and is a
     *   member of the group as stored; anybody else legacy;
     * - fewer than [minTargets] sender-key targets, two unless a test build says otherwise --
     *   everybody legacy ("Too few sender-key-capable users"), because a multi-recipient send
     *   to one person costs a distribution message and buys nothing. One is upstream's internal
     *   "remove sender key minimum" (`InternalValues.removeSenderKeyMinimum`), and upstream
     *   sends a story to one person by sender key, so the server takes a send to one.
     *
     * One place this is not upstream's, on purpose. Upstream leaves out anybody marked
     * unregistered (`unregisteredTargets`, GroupSendUtil.java ~260) and can afford to: its
     * directory refresh clears a false mark, and any message from them clears it too
     * (`Recipient.externalPush` -> `markRegistered`). Here the mark comes from one send that
     * answered 404 and nothing like that refresh exists, so leaving them out could cut a member
     * off from the group for good. [flagged] members are still sent to, one by one, as every
     * member was before sender keys: a real 404 comes back as an unregistered failure, as it
     * did, and a success clears the mark ([SignalContactStore.markRegistered]). They are only
     * kept out of the sender-key send, where one 404 sends everybody back one by one.
     */
    fun split(
        targets: List<ServiceId>,
        state: Stored?,
        minTargets: Int = MIN_SENDER_KEY_TARGETS,
        flagged: (ServiceId) -> Boolean
    ): Split {
        // Null only from the switch (SignalStore.sendRoute), or a group just made whose kept
        // row could not be read.
        if (state == null) return Split(emptyList(), targets, "no stored group state", "switch on")
        if (state.endorsementsExpireAt == 0L || state.endorsements.isEmpty()) {
            return Split(emptyList(), targets, "no group send endorsements", "no endorsement")
        }
        val members = state.members.toSet()
        val (senderKey, legacy) = targets.partition { target ->
            target is ServiceId.ACI && target.toString() in members && target.toString() in state.endorsements &&
                !flagged(target)
        }
        if (senderKey.size < maxOf(1, minTargets)) {
            val fallback = when {
                targets.isEmpty() -> "no other members"
                senderKey.size == 1 -> "one member only"
                else -> "no member can take it"
            }
            return Split(emptyList(), targets, "too few sender-key-capable members (${senderKey.size})", fallback)
        }
        return Split(
            senderKey, legacy, "sender key for ${senderKey.size} of ${targets.size}",
            if (legacy.isEmpty()) "" else "some members cannot take it"
        )
    }

    /**
     * What one member's send result says about whether they are on Signal: true when it
     * reached them, false when the server said they are not registered, null when it says
     * neither (a network failure, an identity change).
     */
    fun registeredAfter(result: org.whispersystems.signalservice.api.messages.SendMessageResult): Boolean? = when {
        result.isSuccess -> true
        result.isUnregisteredFailure -> false
        else -> null
    }

    /** The hex form the table is keyed by. */
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** The group's public identifier, from its master key. */
    fun groupIdOf(masterKey: ByteArray): String = hex(
        org.signal.libsignal.zkgroup.groups.GroupSecretParams
            .deriveFromMasterKey(org.signal.libsignal.zkgroup.groups.GroupMasterKey(masterKey))
            .publicParams
            .groupIdentifier
            .serialize()
    )

    internal fun joined(ids: Collection<String>): String = ids.joinToString("\n")
    internal fun parsed(text: String?): List<String> = text.orEmpty().lines().filter { it.isNotBlank() }
}

/**
 * One lock per group, by the group's public identifier in hex ([GroupSendState.groupIdOf]),
 * held across everything that hands out, records or replaces our sender key for that group:
 * a whole send by sender key (the age check and rotation, the library's hand-out of the key,
 * its `markSenderKeySharedWith`, the encryption), a resend that attaches the key, and the
 * rotation when a fetch finds somebody gone or that we have left.
 *
 * Upstream gets the same from its job queue: a group's sends run one at a time on the thread's
 * queue (`PushGroupSendJob`, queued per recipient), and `rotateOurKey` runs under the session
 * lock. Without it, two sends to one group interleaved -- a rotation in one between the other's
 * hand-out and its `markSenderKeySharedWith` (SignalServiceMessageSender `sendGroupMessage`) --
 * recorded devices as holding a key they never got, and they could not read what followed.
 *
 * ⚠ **Lock order: a group's lock, then the store lock** ([ProtocolDatabase.lock], which is
 * also libsignal's session lock). A group's lock is never taken with the store lock held, and
 * one thread never holds two groups' locks. Reentrant, so a send that rotates, or a save
 * that rotates, takes it again freely.
 */
internal object GroupSendLocks {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    fun <T> withGroup(groupId: String, body: () -> T): T {
        val lock = locks.computeIfAbsent(groupId) { java.util.concurrent.locks.ReentrantLock() }
        lock.lock()
        try {
            return body()
        } finally {
            lock.unlock()
        }
    }
}

/**
 * The SQL behind [GroupSendState], in the protocol store beside the sender keys it governs, so
 * the bookkeeping for one key and the key itself are under the same lock.
 */
internal class GroupSendStateStore(private val db: ProtocolDatabase) {

    private companion object {
        /** What the `ended` column holds: 0, or one of these. See [ended]. */
        const val ENDED = 1
        const val ENDED_AND_TOLD = 2
    }

    fun load(masterKey: ByteArray): GroupSendState.Stored? = loadById(GroupSendState.groupIdOf(masterKey))

    /** By public identifier, for a retry receipt that knows only that. */
    fun loadByIdentifier(groupIdentifier: ByteArray): GroupSendState.Stored? =
        loadById(GroupSendState.hex(groupIdentifier))

    private fun loadById(groupId: String): GroupSendState.Stored? = withStoreLock(db) {
        val row = db.readableDatabase.rawQuery(
            """
            SELECT master_key, distribution_id, revision, members, admins, announcement_only,
                   is_member, stale, endorsements_expiration, seen_revision, ended
            FROM group_send_state WHERE group_id = ?
            """.trimIndent(),
            arrayOf(groupId)
        ).use { c ->
            if (!c.moveToFirst()) return@withStoreLock null
            GroupSendState.Stored(
                groupId = groupId,
                masterKey = c.getBlob(0),
                distributionId = DistributionId.from(c.getString(1)),
                revision = c.getInt(2),
                members = GroupSendState.parsed(c.getString(3)),
                admins = GroupSendState.parsed(c.getString(4)).toSet(),
                announcementOnly = c.getInt(5) != 0,
                isMember = c.getInt(6) != 0,
                stale = c.getInt(7) != 0,
                endorsementsExpireAt = c.getLong(8),
                endorsements = emptyMap(),
                seenRevision = c.getInt(9),
                ended = c.getInt(10) != 0
            )
        }
        val endorsements = db.readableDatabase.rawQuery(
            "SELECT aci, endorsement FROM group_send_endorsement WHERE group_id = ?",
            arrayOf(groupId)
        ).use { c ->
            val map = mutableMapOf<String, ByteArray>()
            while (c.moveToNext()) map[c.getString(0)] = c.getBlob(1)
            map
        }
        row.copy(endorsements = endorsements)
    }

    /**
     * Keeps what a fetch of the group said, after a fetch.
     *
     * [endorsements] null means the fetch brought none (or they would not verify). Then, as
     * upstream's `GroupTable.update` does, endorsements already held are kept -- unless
     * members came or went, when they no longer describe the group and are cleared, with the
     * expiration, so the next send asks again.
     *
     * A member gone rotates our key for the group: upstream's `SenderKeyUtil.rotateOurKey` in
     * the same place. [selfAci] is whose key that is.
     *
     * ⚠ Never backwards ([GroupSendState.mayReplace]). Two fetches of one group can be in
     * flight at once -- a send's and the receiver's -- and the slower may carry the older
     * revision. Written last, it used to replace the newer row whole: a removed member back in
     * the list, stale cleared, endorsements for them restored. The compare and the write are
     * one step under the store lock, so nothing can be saved between the read of the kept
     * revision and the write. `seen_revision` only ever grows, so a fetch that started before a
     * newer revision was seen leaves the row still behind it.
     */
    fun saved(
        masterKey: ByteArray,
        revision: Int,
        members: List<String>,
        admins: Set<String>,
        announcementOnly: Boolean,
        endorsements: org.whispersystems.signalservice.api.groupsv2.ReceivedGroupSendEndorsements?,
        selfAci: String?,
        now: Long = System.currentTimeMillis()
    ) = GroupSendLocks.withGroup(GroupSendState.groupIdOf(masterKey)) { withStoreLock(db) {
        val groupId = GroupSendState.groupIdOf(masterKey)
        val before = loadById(groupId)
        if (before?.ended == true) {
            Timber.i("signal group send: a fetch answered for a group already ended; not written")
            return@withStoreLock
        }
        if (!GroupSendState.mayReplace(before, revision)) {
            Timber.i("signal group send: a fetch answered revision %d after %d was kept; not written", revision, before?.revision)
            return@withStoreLock
        }
        val distributionId = before?.distributionId ?: DistributionId.create()
        val removed = before?.let { GroupSendState.removed(it.members, members) }.orEmpty()
        val added = before?.let { members.toSet() - it.members.toSet() }.orEmpty()
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            val keepOld = endorsements == null && removed.isEmpty() && added.isEmpty()
            val expiration = when {
                endorsements != null -> endorsements.expirationMs
                keepOld -> before?.endorsementsExpireAt ?: 0L
                else -> 0L
            }
            database.execSQL(
                """
                INSERT INTO group_send_state (group_id, master_key, distribution_id, revision, members,
                  admins, announcement_only, is_member, stale, endorsements_expiration, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1, 0, ?, ?)
                ON CONFLICT(group_id) DO UPDATE SET
                  revision = excluded.revision, members = excluded.members, admins = excluded.admins,
                  announcement_only = excluded.announcement_only, is_member = 1, stale = 0,
                  seen_revision = MAX(seen_revision, excluded.revision),
                  endorsements_expiration = excluded.endorsements_expiration,
                  fetched_at = excluded.fetched_at
                """.trimIndent(),
                arrayOf<Any?>(
                    groupId, masterKey, distributionId.toString(), revision,
                    GroupSendState.joined(members), GroupSendState.joined(admins),
                    if (announcementOnly) 1 else 0, expiration, now
                )
            )
            if (!keepOld) {
                database.execSQL("DELETE FROM group_send_endorsement WHERE group_id = ?", arrayOf<Any?>(groupId))
            }
            endorsements?.endorsements?.forEach { (aci, endorsement) ->
                database.execSQL(
                    "INSERT OR REPLACE INTO group_send_endorsement (group_id, aci, endorsement) VALUES (?, ?, ?)",
                    arrayOf<Any?>(groupId, aci.toString(), endorsement.serialize())
                )
            }
            if (removed.isNotEmpty() && selfAci != null) {
                Timber.i("signal sender key: %d member(s) left a group; rotating our key for it", removed.size)
                rotate(distributionId, selfAci)
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    } }

    /**
     * The server says this account is not in the group, or the group has ended: nothing more
     * is sent to it, so our key for it and the record of who holds that key go. If we are added
     * back, a new key is made and handed out on the first send. Upstream keeps them until the
     * thread is deleted too (`GroupTable.clearGroupDataIfLeftAndInactive`); forgetting sooner
     * only means one fresh key, never a member who cannot read.
     */
    fun left(masterKey: ByteArray, selfAci: String?) = GroupSendLocks.withGroup(GroupSendState.groupIdOf(masterKey)) { withStoreLock(db) {
        val stored = load(masterKey) ?: return@withStoreLock
        // Also one revision past what is kept: a fetch from before the removal, finishing after
        // this, may write its revision back (it is not older) but leaves the row behind and so
        // read again, never sent to on its word.
        db.writableDatabase.execSQL(
            "UPDATE group_send_state SET is_member = 0, endorsements_expiration = 0, " +
                "seen_revision = MAX(seen_revision, revision + 1) WHERE group_id = ?",
            arrayOf<Any?>(stored.groupId)
        )
        db.writableDatabase.execSQL(
            "DELETE FROM group_send_endorsement WHERE group_id = ?", arrayOf<Any?>(stored.groupId)
        )
        if (selfAci != null) rotate(stored.distributionId, selfAci)
    } }

    /**
     * An administrator ended the group. As [left], and remembered: upstream's `isTerminated`.
     * The members go with it, as upstream empties the list of a group that is over; a group with
     * no row yet is given one.
     *
     * [told] is whether the ending itself has been read here, or was made here. Until then only
     * the server has said so, and what was written before the ending may still be on its way:
     * nothing can be sent, and what arrives is still taken. Afterwards nothing is; see [isOver].
     */
    fun ended(masterKey: ByteArray, selfAci: String?, told: Boolean) = GroupSendLocks.withGroup(GroupSendState.groupIdOf(masterKey)) { withStoreLock(db) {
        left(masterKey, selfAci)
        db.writableDatabase.execSQL(
            """
            INSERT INTO group_send_state (group_id, master_key, distribution_id, revision, members,
              admins, is_member, fetched_at, ended)
            VALUES (?, ?, ?, 0, '', '', 0, 0, ?)
            ON CONFLICT(group_id) DO UPDATE SET ended = max(ended, excluded.ended), is_member = 0,
              members = '', admins = ''
            """.trimIndent(),
            arrayOf<Any?>(
                GroupSendState.groupIdOf(masterKey), masterKey, DistributionId.create().toString(),
                if (told) ENDED_AND_TOLD else ENDED
            )
        )
    } }

    /** Whether the group has been ended. See [ended]. */
    fun isEnded(masterKey: ByteArray): Boolean = endedById(GroupSendState.groupIdOf(masterKey)) >= ENDED

    /** Whether the ending has been read, so that nothing more in the group is taken. See [ended]. */
    fun isOver(masterKey: ByteArray): Boolean = endedById(GroupSendState.groupIdOf(masterKey)) >= ENDED_AND_TOLD

    /** The same by public identifier, for a typing message, which knows only that. */
    fun isOverByIdentifier(groupIdentifier: ByteArray): Boolean =
        endedById(GroupSendState.hex(groupIdentifier)) >= ENDED_AND_TOLD

    private fun endedById(groupId: String): Int = withStoreLock(db) {
        db.readableDatabase.rawQuery(
            "SELECT ended FROM group_send_state WHERE group_id = ?", arrayOf(groupId)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** The group changed, here or elsewhere: read it again before the next send. */
    fun markStale(masterKey: ByteArray) = withStoreLock(db) {
        db.writableDatabase.execSQL(
            "UPDATE group_send_state SET stale = 1 WHERE group_id = ?",
            arrayOf<Any?>(GroupSendState.groupIdOf(masterKey))
        )
    }

    /**
     * Something named the group at [revision]; a kept copy older than that is behind until a
     * fetch brings it to [revision] or past. Only ever raised. See [GroupSendState.Stored.behind].
     */
    fun sawRevision(masterKey: ByteArray, revision: Int) = withStoreLock(db) {
        db.writableDatabase.execSQL(
            "UPDATE group_send_state SET seen_revision = MAX(seen_revision, ?) WHERE group_id = ?",
            arrayOf<Any?>(revision, GroupSendState.groupIdOf(masterKey))
        )
    }

    /**
     * Throws our key for this distribution away and forgets who held it, so the next send makes
     * a new one and hands it to everybody. Upstream's `SenderKeyUtil.rotateOurKey`.
     *
     * ⚠ Only with the group's lock held ([GroupSendLocks]): from [saved] and [left], which take
     * it, and from a send, which holds it. A rotation inside another send's hand-out would
     * leave devices recorded as holding a key they were never given.
     */
    fun rotate(distributionId: DistributionId, selfAci: String) = withStoreLock(db) {
        SignalSenderKeyStore(db).deleteAllFor(ServiceId.normalizeAddressName(selfAci), distributionId.asUuid())
        db.writableDatabase.execSQL(
            "DELETE FROM sender_key_shared WHERE distribution_id = ${distributionId.asUuid().toSqlBlobLiteral()}"
        )
        GroupRouteCounter.rotated()
    }

    /**
     * Forgets that these devices hold our key for this one distribution: upstream's
     * `SenderKeySharedTable.delete(distributionId, addresses)`, used when one of them says it
     * could not read a sender-key message.
     */
    fun forgetShared(distributionId: DistributionId, address: org.signal.libsignal.protocol.SignalProtocolAddress) =
        withStoreLock(db) {
            db.writableDatabase.execSQL(
                "DELETE FROM sender_key_shared WHERE address = ? AND device_id = ? " +
                    "AND distribution_id = ${distributionId.asUuid().toSqlBlobLiteral()}",
                arrayOf<Any?>(ServiceId.normalizeAddressName(address.name), address.deviceId)
            )
        }

    /** When our key for this distribution was made, or -1. */
    fun ourKeyCreatedAt(distributionId: DistributionId, selfAci: String, deviceId: Int): Long =
        SignalSenderKeyStore(db).createdAt(
            org.signal.libsignal.protocol.SignalProtocolAddress(ServiceId.normalizeAddressName(selfAci), deviceId),
            distributionId.asUuid()
        )
}
