package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SendFailure
import com.wanderwildwood.kotozute.repository.SendRefused
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.messages.SendMessageResult
import org.whispersystems.signalservice.api.push.DistributionId
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.api.push.exceptions.NotFoundException
import org.whispersystems.signalservice.api.push.exceptions.RateLimitException
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.exceptions.InvalidUnidentifiedAccessHeaderException
import java.util.Optional
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Group sends by sender key, with fakes for everything that would touch the network.
 *
 * Three layers, tested apart:
 *
 * - [GroupSendState.split] and [GroupSendState.forSend]: who goes by sender key, and when the
 *   group is read from the server first. These are this app's code, run as they are.
 * - [GroupRoute]: the order of a send -- sender key, fallbacks, one by one, the transcript
 *   refused after the members had it. This app's code, run against a fake [GroupRoute.Io].
 * - [KeyHolders]: a model of what the library's `sendGroupMessage` does with the record of who
 *   holds our key (`getSenderKeySharedWith` / `markSenderKeySharedWith` /
 *   `clearSenderKeySharedWith`), as read in SignalServiceMessageSender, driving the same
 *   [GroupRoute]. It shows which devices are sent the key on each send given that contract;
 *   the library's own loop needs a real test group (see the lead's test plan).
 *
 * Invented people only: Ada Whitlock, Tomas Reyes, and their friends.
 */
class GroupSenderKeyTest {

    private fun aci(n: Int) = ServiceId.ACI.from(UUID.fromString("00000000-0000-4000-8000-00000000000$n"))
    private val ada = aci(1)
    private val tomas = aci(2)
    private val wren = aci(3)
    private val self = aci(9)
    private val pniOnly = ServiceId.PNI.from(UUID.fromString("00000000-0000-4000-8000-0000000000aa"))

    private val now = 1_790_000_000_000L
    private val at = 1_789_999_999_000L
    private val content = Content(dataMessage = DataMessage(body = "Picnic on Saturday?", timestamp = at))

    private fun state(
        members: List<ServiceId> = listOf(self, ada, tomas, wren),
        endorsed: List<ServiceId> = members,
        expiresAt: Long = now + TimeUnit.DAYS.toMillis(1),
        stale: Boolean = false,
        isMember: Boolean = true
    ) = GroupSendState.Stored(
        groupId = "ab", masterKey = ByteArray(32), distributionId = DistributionId.from("11111111-2222-4333-8444-555555555555"),
        revision = 7, members = members.map { it.toString() }, admins = emptySet(), announcementOnly = false,
        isMember = isMember, stale = stale, endorsementsExpireAt = expiresAt,
        endorsements = endorsed.associate { it.toString() to byteArrayOf(1) }
    )

    private fun ok(who: ServiceId, unidentified: Boolean = true) =
        SendMessageResult.success(SignalServiceAddress(who), listOf(1), unidentified, false, 10, Optional.of(content))

    // --- who goes by sender key --------------------------------------------------------------

    @Test
    fun `members with endorsements go by sender key`() {
        val split = GroupSendState.split(listOf(ada, tomas, wren), state()) { false }
        assertEquals(listOf(ada, tomas, wren), split.senderKey)
        assertTrue(split.legacy.isEmpty())
    }

    @Test
    fun `a member without the capability goes one by one, as upstream decides it`() {
        // No endorsement, not an ACI, or not a member as kept: one by one, the rest by key.
        val s = state(members = listOf(self, ada, tomas, wren), endorsed = listOf(self, ada, tomas))
        val split = GroupSendState.split(listOf(ada, tomas, wren, pniOnly), s) { false }
        assertEquals(listOf(ada, tomas), split.senderKey)
        assertEquals(listOf(wren, pniOnly), split.legacy)
    }

    @Test
    fun `fewer than two sender-key members sends everybody one by one`() {
        val s = state(endorsed = listOf(self, ada))
        val split = GroupSendState.split(listOf(ada, tomas, wren), s, minTargets = 2) { false }
        assertTrue(split.senderKey.isEmpty())
        assertEquals(listOf(ada, tomas, wren), split.legacy)
    }

    @Test
    fun `one sender-key member goes by sender key only when a test build lowers the minimum to one`() {
        // Ada is the only other member, endorsed: a group of two.
        val s = state(members = listOf(self, ada), endorsed = listOf(self, ada))
        val atTwo = GroupSendState.split(listOf(ada), s, minTargets = 2) { false }
        assertTrue(atTwo.senderKey.isEmpty())
        assertEquals(listOf(ada), atTwo.legacy)
        val atOne = GroupSendState.split(listOf(ada), s, minTargets = 1) { false }
        assertEquals(listOf(ada), atOne.senderKey)
        assertTrue(atOne.legacy.isEmpty())
        // A minimum of one still needs somebody who can take it: nobody endorsed is the old send.
        val nobody = GroupSendState.split(listOf(ada), state(members = listOf(self, ada), endorsed = listOf(self)), minTargets = 1) { false }
        assertTrue(nobody.senderKey.isEmpty())
        // And nothing below one: zero is treated as one, so an empty group never goes by key.
        assertTrue(GroupSendState.split(emptyList(), s, minTargets = 0) { false }.senderKey.isEmpty())
    }

    @Test
    fun `expired endorsements are dropped before the split, so everybody goes one by one`() {
        val expired = state(expiresAt = now - 1_000)
        val usable = GroupSendState.withoutExpiredEndorsements(expired, now)!!
        assertEquals(0L, usable.endorsementsExpireAt)
        assertTrue(usable.endorsements.isEmpty())
        // Only the endorsements go: the group, its key and its members are as kept.
        assertEquals(expired.distributionId, usable.distributionId)
        assertEquals(expired.members, usable.members)
        val split = GroupSendState.split(listOf(ada, tomas, wren), usable) { false }
        assertTrue(split.senderKey.isEmpty())
        assertEquals(listOf(ada, tomas, wren), split.legacy)
        assertEquals("no endorsement", split.fallback)
        // Expiring this very millisecond counts as expired, as upstream's `<=` does.
        assertEquals(0L, GroupSendState.withoutExpiredEndorsements(state(expiresAt = now), now)!!.endorsementsExpireAt)
    }

    @Test
    fun `endorsements not yet expired, none at all, or no state are left as they are`() {
        val fresh = state(expiresAt = now + 1_000)
        assertTrue(GroupSendState.withoutExpiredEndorsements(fresh, now) === fresh)
        val none = state(expiresAt = 0L)
        assertTrue(GroupSendState.withoutExpiredEndorsements(none, now) === none)
        assertNull(GroupSendState.withoutExpiredEndorsements(null, now))
    }

    @Test
    fun `no endorsements, or the switch off, is the old send`() {
        assertTrue(GroupSendState.split(listOf(ada, tomas), state(expiresAt = 0L)) { false }.senderKey.isEmpty())
        val off = GroupSendState.split(listOf(ada, tomas), null) { true }
        assertEquals(listOf(ada, tomas), off.legacy)
    }

    @Test
    fun `a member marked unregistered by one 404 is still sent to, one by one, and the mark clears on success`() {
        val marked = mutableSetOf<ServiceId>(wren)
        val split = GroupSendState.split(listOf(ada, tomas, wren), state()) { it in marked }
        assertEquals(listOf(ada, tomas), split.senderKey)
        assertEquals(listOf(wren), split.legacy)
        // Sent: Ada and Tomas together, Wren on her own after, as a recipient update.
        val io = FakeIo()
        val outcome = send(io, split)
        outcome as GroupSendGuard.Outcome.Finished
        assertEquals(listOf(listOf<ServiceId>(wren) to true), io.legacyCalls)
        // Her copy reached her, so the mark goes, as SignalSender's noteIfNotRegistered does.
        outcome.results.forEach { r ->
            when (GroupSendState.registeredAfter(r)) {
                true -> marked -= r.address.serviceId
                false -> marked += r.address.serviceId
                null -> Unit
            }
        }
        assertTrue(marked.isEmpty())
        assertEquals(listOf(ada, tomas, wren), GroupSendState.split(listOf(ada, tomas, wren), state()) { it in marked }.senderKey)
        // A real 404 still comes back as one, and marks them.
        assertEquals(false, GroupSendState.registeredAfter(SendMessageResult.unregisteredFailure(SignalServiceAddress(wren))))
        assertNull(GroupSendState.registeredAfter(SendMessageResult.networkFailure(SignalServiceAddress(wren))))
    }

    // --- when the group is read first --------------------------------------------------------

    @Test
    fun `a kept group with good endorsements is not read again`() {
        val kept = state()
        assertNull(GroupSendState.refreshReason(kept, now))
        val used = GroupSendState.forSend(ByteArray(32), kept, now, { fail("fetched"); error("") }, { null })
        assertEquals(kept, used)
    }

    @Test
    fun `an expired endorsement is refreshed, and the send then goes by sender key`() {
        val expired = state(expiresAt = now - 1)
        assertNotNull(GroupSendState.refreshReason(expired, now))
        // Within two hours of expiry counts too, as upstream's margin.
        assertNotNull(GroupSendState.refreshReason(state(expiresAt = now + TimeUnit.MINUTES.toMillis(90)), now))
        var fetched = 0
        val fresh = state(expiresAt = now + TimeUnit.DAYS.toMillis(2)).copy(revision = 8)
        val used = GroupSendState.forSend(
            ByteArray(32), expired, now,
            { fetched++; SignalGroups.Outcome.Got(SignalGroups.Group("Picnic", fresh.members, revision = 8)) },
            { fresh }
        )
        assertEquals(1, fetched)
        assertEquals(fresh, used)
        assertEquals(listOf(ada, tomas, wren), GroupSendState.split(listOf(ada, tomas, wren), used) { false }.senderKey)
    }

    @Test
    fun `a missing endorsement, a newer revision or a past refusal reads the group first`() {
        assertNotNull(GroupSendState.refreshReason(state(endorsed = listOf(self, ada, tomas)), now))
        assertNotNull(GroupSendState.refreshReason(state(stale = true), now))
        assertNotNull(GroupSendState.refreshReason(state(isMember = false), now))
    }

    @Test
    fun `a read for endorsements only that cannot be made sends with what is kept`() {
        val kept = state(expiresAt = now - 1)
        val used = GroupSendState.forSend(ByteArray(32), kept, now, { SignalGroups.Outcome.Unknown("offline") }, { null })
        assertEquals(kept, used)
    }

    @Test
    fun `a kept group known to be behind is not sent to when the read fails`() {
        fun refusal(kept: GroupSendState.Stored): SendFailure = try {
            GroupSendState.forSend(ByteArray(32), kept, now, { SignalGroups.Outcome.Unknown("offline") }, { kept })
            error("not refused")
        } catch (e: SendRefused) {
            e.failure
        }
        // A newer revision seen (the owner removed somebody), or the last send said to read it.
        assertEquals(SendFailure.GroupUnreachable, refusal(state().copy(seenRevision = 8)))
        assertEquals(SendFailure.GroupUnreachable, refusal(state(stale = true)))
        // Behind and with expired endorsements too: still refused, not "what we have".
        assertEquals(SendFailure.GroupUnreachable, refusal(state(stale = true, expiresAt = now - 1)))
    }

    @Test
    fun `a group kept as ended is refused without asking anybody`() {
        try {
            GroupSendState.forSend(ByteArray(32), state().copy(ended = true), now, { fail("fetched"); error("") }, { null })
            fail("not refused")
        } catch (e: SendRefused) {
            assertEquals(SendFailure.GroupEnded, e.failure)
        }
    }

    @Test
    fun `removed, ended, or nothing kept and no answer, is refused as before`() {
        fun refusal(outcome: SignalGroups.Outcome, kept: GroupSendState.Stored?): SendFailure = try {
            GroupSendState.forSend(ByteArray(32), kept, now, { outcome }, { null })
            error("not refused")
        } catch (e: SendRefused) {
            e.failure
        }
        assertEquals(SendFailure.NotInGroup, refusal(SignalGroups.Outcome.NotAMember, state(stale = true)))
        assertEquals(SendFailure.GroupEnded, refusal(SignalGroups.Outcome.Gone, null))
        assertEquals(SendFailure.GroupUnreachable, refusal(SignalGroups.Outcome.Unknown("offline"), null))
    }

    @Test
    fun `a read the store did not keep sends to the members read, not the old row`() {
        // Kept at 7 with Wren; the read says 8 without Wren, and writing it down failed.
        val old = state(stale = true)
        val read = SignalGroups.Group("Picnic", listOf(self, ada, tomas).map { it.toString() }, revision = 8)
        val used = GroupSendState.forSend(ByteArray(32), old, now, { SignalGroups.Outcome.Got(read) }, { old })
        assertEquals(8, used.revision)
        assertFalse(wren.toString() in used.members)
        // With nothing to send by, everybody goes one by one.
        assertTrue(GroupSendState.split(listOf(ada, tomas), used) { false }.senderKey.isEmpty())
        // A reload at the revision read (or a newer one) is used as it is.
        val fresh = state(members = listOf(self, ada, tomas)).copy(revision = 8)
        assertEquals(fresh, GroupSendState.forSend(ByteArray(32), old, now, { SignalGroups.Outcome.Got(read) }, { fresh }))
    }

    @Test
    fun `with the switch on every send reads the group and goes one by one, as before sender keys`() {
        val kept = state()
        // Kept and good, but read anyway, every time, and the members read are the ones used.
        var fetched = 0
        val read = SignalGroups.Group("Picnic", listOf(self, ada, tomas).map { it.toString() }, revision = 9)
        repeat(2) {
            val used = GroupSendState.forSend(
                ByteArray(32), kept, now, { fetched++; SignalGroups.Outcome.Got(read) }, { kept }, legacyOnly = true
            )
            assertEquals(read.members, used.members)
            assertEquals(9, used.revision)
        }
        assertEquals(2, fetched)
        // A read that cannot be made is refused, whatever is kept.
        try {
            GroupSendState.forSend(ByteArray(32), kept, now, { SignalGroups.Outcome.Unknown("offline") }, { kept }, legacyOnly = true)
            fail("sent")
        } catch (e: SendRefused) {
            assertEquals(SendFailure.GroupUnreachable, e.failure)
        }
        // And with no state to send by (the route is null), everybody one by one, nobody held
        // back, no key rotated.
        val split = GroupSendState.split(listOf(ada, tomas, wren), null) { it == wren }
        assertEquals(listOf(ada, tomas, wren), split.legacy)
        val io = FakeIo()
        send(io, split)
        assertTrue(io.senderKeyCalls.isEmpty())
        assertEquals(0, io.rotations)
        assertEquals(listOf(listOf<ServiceId>(ada, tomas, wren) to false), io.legacyCalls)
    }

    @Test
    fun `a group read but not kept goes one by one`() {
        val used = GroupSendState.forSend(
            ByteArray(32), null, now,
            { SignalGroups.Outcome.Got(SignalGroups.Group("Picnic", listOf(ada.toString(), tomas.toString()), revision = 3)) },
            { null }
        )
        assertEquals(3, used.revision)
        assertTrue(GroupSendState.split(listOf(ada, tomas), used) { false }.senderKey.isEmpty())
    }

    // --- rotation ----------------------------------------------------------------------------

    @Test
    fun `our key is rotated after fourteen days, and when somebody leaves`() {
        assertFalse(GroupSendState.keyTooOld(-1L, now))
        assertFalse(GroupSendState.keyTooOld(now - TimeUnit.DAYS.toMillis(13), now))
        assertTrue(GroupSendState.keyTooOld(now - TimeUnit.DAYS.toMillis(15), now))
        assertEquals(setOf("b"), GroupSendState.removed(listOf("a", "b", "c"), listOf("a", "c", "d")))
        assertTrue(GroupSendState.removed(listOf("a"), listOf("a", "d")).isEmpty())
    }

    // --- the order of a send -----------------------------------------------------------------

    /** A fake of the two library calls, and a record of what was asked of it. */
    private open inner class FakeIo : GroupRoute.Io {
        var rotations = 0
        var stale = 0
        val senderKeyCalls = mutableListOf<List<ServiceId>>()
        val legacyCalls = mutableListOf<Pair<List<ServiceId>, Boolean>>()

        override fun rotateIfOld() { rotations++ }

        override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
            senderKeyCalls += targets
            val results = targets.map { ok(it) }
            reached(results)
            return results
        }

        override fun legacy(targets: List<ServiceId>, recipientUpdate: Boolean, delivery: GroupSendGuard.Delivery): List<SendMessageResult> {
            legacyCalls += targets to recipientUpdate
            val results = targets.map { ok(it, unidentified = false) }
            results.forEach { delivery.onPartialSendComplete(it) }
            delivery.onMessageSent()
            return results
        }

        override fun markStale() { stale++ }
    }

    private fun send(io: GroupRoute.Io, split: GroupSendState.Split, by: MutableSet<String> = mutableSetOf()) =
        GroupSendGuard.run { delivery -> GroupRoute(io).send(split, true, delivery, by) }

    @Test
    fun `sender-key members are sent once, together, after the key age is checked`() {
        val io = FakeIo()
        val by = mutableSetOf<String>()
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas, wren), emptyList(), "test"), by)
        assertTrue(outcome is GroupSendGuard.Outcome.Finished)
        assertEquals(listOf(listOf(ada, tomas, wren)), io.senderKeyCalls)
        assertTrue(io.legacyCalls.isEmpty())
        assertEquals(1, io.rotations)
        assertEquals(setOf(ada, tomas, wren).map { it.toString() }.toSet(), by)
    }

    @Test
    fun `a member without the capability is sent one by one after, as a recipient update`() {
        val io = FakeIo()
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas), listOf(pniOnly), "test"))
        outcome as GroupSendGuard.Outcome.Finished
        assertEquals(3, outcome.results.size)
        assertEquals(listOf(listOf<ServiceId>(pniOnly) to true), io.legacyCalls)
    }

    @Test
    fun `refused endorsements fall back to one by one for that send and read the group next time`() {
        val io = object : FakeIo() {
            override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
                senderKeyCalls += targets
                throw InvalidUnidentifiedAccessHeaderException()
            }
        }
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas), listOf(wren), "test"))
        outcome as GroupSendGuard.Outcome.Finished
        assertEquals(3, outcome.results.count { it.isSuccess })
        assertEquals(listOf(listOf<ServiceId>(ada, tomas, wren) to false), io.legacyCalls)
        assertEquals(1, io.stale)
    }

    @Test
    fun `somebody unregistered on the server falls back the same way`() {
        val io = object : FakeIo() {
            override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> =
                throw NotFoundException("not found")
        }
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas), emptyList(), "test"))
        outcome as GroupSendGuard.Outcome.Finished
        assertEquals(listOf(listOf<ServiceId>(ada, tomas) to false), io.legacyCalls)
        assertEquals(1, io.stale)
    }

    @Test
    fun `unusable endorsements send everybody one by one without trying sender key`() {
        val io = FakeIo()
        val outcome = GroupSendGuard.run { d ->
            GroupRoute(io).send(GroupSendState.Split(listOf(ada, tomas), emptyList(), "t"), false, d, mutableSetOf())
        }
        assertTrue(outcome is GroupSendGuard.Outcome.Finished)
        assertTrue(io.senderKeyCalls.isEmpty())
        assertEquals(0, io.rotations)
        assertEquals(listOf(listOf<ServiceId>(ada, tomas) to false), io.legacyCalls)
    }

    @Test
    fun `a group of only ourselves still sends our other devices their copy`() {
        val io = FakeIo()
        send(io, GroupSendState.Split(emptyList(), emptyList(), "t"))
        assertEquals(listOf(emptyList<ServiceId>() to false), io.legacyCalls)
    }

    @Test
    fun `rate limited after the members had it is still sent, with the transcript owed`() {
        val limited = RateLimitException(413, "Rate limit exceeded", Optional.of(60_000L))
        val io = object : FakeIo() {
            override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
                senderKeyCalls += targets
                reached(targets.map { ok(it) })
                // The library sends the transcript after the members, and it is refused.
                throw limited
            }
        }
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas), listOf(wren), "test"))
        // The one-by-one member is still sent to, before the refusal is passed on.
        assertEquals(listOf(listOf<ServiceId>(wren) to true), io.legacyCalls)
        outcome as GroupSendGuard.Outcome.ReachedThenThrew
        assertTrue(outcome.membersDone)
        assertEquals(setOf(ada, tomas, wren), outcome.reached.map { it.address.serviceId }.toSet())
        assertEquals(60_000L, SignalSender.retryAfterOf(outcome.failure))
        // And the copy owed to the other devices names everybody reached, under the original
        // timestamp.
        val transcript = OwedTranscripts.transcriptOf(
            content, at, outcome.reached.map { it.address.serviceId.toByteString() to null }, now, okio.ByteString.EMPTY
        )!!
        assertEquals(at, transcript.syncMessage!!.sent!!.timestamp)
        assertEquals(3, transcript.syncMessage!!.sent!!.unidentifiedStatus.size)
    }

    @Test
    fun `rate limited before anybody had it is not sent`() {
        val io = object : FakeIo() {
            override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> =
                throw RateLimitException(413, "Rate limit exceeded", Optional.of(60_000L))
        }
        val outcome = send(io, GroupSendState.Split(listOf(ada, tomas), listOf(wren), "test"))
        assertTrue(outcome is GroupSendGuard.Outcome.Threw)
        assertTrue(io.legacyCalls.isEmpty())
    }

    // --- who is handed the key: the library's contract, modelled -----------------------------

    /**
     * Who holds our key, by (member, device), and each member's devices on the server. The
     * fake [senderKey] does what `sendGroupMessage` does with them: hands the key to every
     * device not recorded as holding it, records them, then sends once; a 409 for a member's
     * new or removed device clears that member's devices from the record
     * (`handleMismatchedDevices` -> `clearSenderKeySharedWith`) and tries again, up to four
     * times (`RETRY_COUNT`).
     */
    private inner class KeyHolders : FakeIo() {
        val holders = mutableSetOf<Pair<ServiceId, Int>>()
        val known = mutableMapOf<ServiceId, MutableSet<Int>>()
        val onServer = mutableMapOf<ServiceId, MutableSet<Int>>()
        val handedOut = mutableListOf<Set<Pair<ServiceId, Int>>>()
        var multiSends = 0
        var attempts = 0

        override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
            senderKeyCalls += targets
            repeat(4) {
                attempts++
                val destinations = targets.flatMap { t -> known.getOrPut(t) { mutableSetOf(1) }.map { t to it } }.toSet()
                val needs = destinations - holders
                if (needs.isNotEmpty()) {
                    handedOut += needs
                    holders += needs
                }
                val mismatched = targets.filter { known[it] != onServer[it] }
                if (mismatched.isEmpty()) {
                    multiSends++
                    val results = targets.map { ok(it) }
                    reached(results)
                    return results
                }
                mismatched.forEach { m ->
                    holders.removeAll { it.first == m }
                    known[m] = onServer.getValue(m).toMutableSet()
                }
            }
            throw java.io.IOException("Failed to resolve conflicts after 4 attempts!")
        }

        /** What the identity store does on a changed key: `DELETE FROM sender_key_shared WHERE address = ?`. */
        fun identityChanged(who: ServiceId) { holders.removeAll { it.first == who } }
    }

    private val trio = GroupSendState.Split(listOf(ada, tomas, wren), emptyList(), "t")

    @Test
    fun `the first send hands the key to everybody and then sends once`() {
        val io = KeyHolders().apply { listOf(ada, tomas, wren).forEach { onServer[it] = mutableSetOf(1) } }
        send(io, trio)
        assertEquals(listOf(setOf(ada to 1, tomas to 1, wren to 1)), io.handedOut)
        assertEquals(1, io.multiSends)
    }

    @Test
    fun `the second send hands the key to nobody`() {
        val io = KeyHolders().apply { listOf(ada, tomas, wren).forEach { onServer[it] = mutableSetOf(1) } }
        send(io, trio)
        send(io, trio)
        assertEquals(1, io.handedOut.size)
        assertEquals(2, io.multiSends)
    }

    @Test
    fun `a new member, or a member's new device, is handed the key alone`() {
        val io = KeyHolders().apply { listOf(ada, tomas).forEach { onServer[it] = mutableSetOf(1) } }
        send(io, GroupSendState.Split(listOf(ada, tomas), emptyList(), "t"))
        io.onServer[wren] = mutableSetOf(1)
        send(io, trio)
        assertEquals(setOf(wren to 1), io.handedOut.last())
        // Tomas links a second device: the server's 409 names it, and only Tomas is re-handed.
        io.onServer.getValue(tomas).add(2)
        send(io, trio)
        assertEquals(setOf(tomas to 1, tomas to 2), io.handedOut.last())
        assertEquals(3, io.multiSends)
    }

    @Test
    fun `a removed device (410) clears that member and they are handed the key again`() {
        val io = KeyHolders().apply {
            listOf(ada, tomas, wren).forEach { onServer[it] = mutableSetOf(1) }
            known[ada] = mutableSetOf(1, 3)
            onServer[ada] = mutableSetOf(1)
        }
        send(io, trio)
        assertEquals(setOf(ada to 1), io.handedOut.last())
        assertEquals(2, io.attempts)
    }

    @Test
    fun `an identity change clears what they held and the next send re-shares`() {
        val io = KeyHolders().apply { listOf(ada, tomas, wren).forEach { onServer[it] = mutableSetOf(1) } }
        send(io, trio)
        io.identityChanged(ada)
        send(io, trio)
        assertEquals(setOf(ada to 1), io.handedOut.last())
    }

    @Test
    fun `devices that never settle give up after four tries`() {
        val io = object : FakeIo() {
            var tries = 0
            override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
                repeat(4) { tries++ }
                throw java.io.IOException("Failed to resolve conflicts after 4 attempts!")
            }
        }
        val outcome = send(io, trio)
        assertTrue(outcome is GroupSendGuard.Outcome.Threw)
        assertEquals(4, io.tries)
        assertTrue(io.legacyCalls.isEmpty())
    }

    // --- the kept revision never goes backwards ----------------------------------------------

    /**
     * The compare-and-save of [GroupSendStateStore.saved] and the raise of
     * [GroupSendStateStore.sawRevision], over one row instead of SQL (there is no SQLite in
     * these tests), under one lock as the store's.
     */
    private class KeptRow {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        var row: GroupSendState.Stored? = null
            private set

        fun saved(fetched: GroupSendState.Stored) {
            lock.lock()
            try {
                val before = row
                if (!GroupSendState.mayReplace(before, fetched.revision)) return
                row = fetched.copy(seenRevision = maxOf(before?.seenRevision ?: 0, fetched.revision))
            } finally {
                lock.unlock()
            }
        }

        fun sawRevision(revision: Int) {
            lock.lock()
            try {
                row = row?.let { it.copy(seenRevision = maxOf(it.seenRevision, revision)) }
            } finally {
                lock.unlock()
            }
        }
    }

    @Test
    fun `an older revision never replaces a newer one`() {
        assertTrue(GroupSendState.mayReplace(null, 1))
        assertTrue(GroupSendState.mayReplace(state(), 7))
        assertTrue(GroupSendState.mayReplace(state(), 8))
        assertFalse(GroupSendState.mayReplace(state(), 6))
    }

    @Test
    fun `a slow fetch of revision 5 finishing after a fast fetch of 6 leaves 6`() {
        val kept = KeptRow()
        val withWren = state(members = listOf(self, ada, tomas, wren)).copy(revision = 5)
        val wrenRemoved = state(members = listOf(self, ada, tomas)).copy(revision = 6)
        val aFetched = java.util.concurrent.CountDownLatch(1)
        val bSaved = java.util.concurrent.CountDownLatch(1)
        // A reads the group before Wren is removed and is slow to write it down.
        val a = Thread {
            aFetched.countDown()
            bSaved.await()
            kept.saved(withWren)
        }
        // B reads it after, and writes first.
        val b = Thread {
            aFetched.await()
            kept.saved(wrenRemoved)
            bSaved.countDown()
        }
        a.start(); b.start()
        a.join(5_000); b.join(5_000)
        assertEquals(6, kept.row!!.revision)
        assertFalse(wren.toString() in kept.row!!.members)
        assertFalse(kept.row!!.behind)
    }

    @Test
    fun `a group change synced from our own primary marks the kept group behind`() {
        val master = ByteArray(32) { 7 }
        // The owner removes Wren on the official app; this device gets the transcript only.
        val transcript = Content(
            syncMessage = org.whispersystems.signalservice.internal.push.SyncMessage(
                sent = org.whispersystems.signalservice.internal.push.SyncMessage.Sent(
                    timestamp = at,
                    message = DataMessage(
                        timestamp = at,
                        groupV2 = org.whispersystems.signalservice.internal.push.GroupContextV2(
                            masterKey = okio.ByteString.of(*master),
                            revision = 8,
                            groupChange = okio.ByteString.of(*byteArrayOf(1, 2, 3))
                        )
                    )
                )
            )
        )
        val named = GroupSendState.revisionsNamed(transcript)
        assertEquals(1, named.size)
        assertTrue(named.single().first.contentEquals(master))
        assertEquals(8, named.single().second)

        val kept = KeptRow()
        kept.saved(state(members = listOf(self, ada, tomas, wren)))
        named.forEach { (_, revision) -> kept.sawRevision(revision) }
        assertTrue(kept.row!!.behind)
        assertNotNull(GroupSendState.refreshReason(kept.row!!, now))
    }

    @Test
    fun `a member's message, an edit, and a context without a revision`() {
        val group = org.whispersystems.signalservice.internal.push.GroupContextV2(
            masterKey = okio.ByteString.of(*ByteArray(32) { 3 }), revision = 4
        )
        assertEquals(listOf(4), GroupSendState.revisionsNamed(Content(dataMessage = DataMessage(groupV2 = group))).map { it.second })
        assertEquals(
            listOf(4),
            GroupSendState.revisionsNamed(
                Content(editMessage = org.whispersystems.signalservice.internal.push.EditMessage(
                    targetSentTimestamp = at, dataMessage = DataMessage(groupV2 = group)
                ))
            ).map { it.second }
        )
        assertTrue(GroupSendState.revisionsNamed(Content(dataMessage = DataMessage(groupV2 = group.copy(revision = null)))).isEmpty())
        assertTrue(GroupSendState.revisionsNamed(content).isEmpty())
    }

    @Test
    fun `a fetch that started before a newer revision was seen leaves the row behind`() {
        val kept = KeptRow()
        kept.saved(state().copy(revision = 6))
        // A message names revision 7 while a fetch that read revision 6 is still on its way.
        kept.sawRevision(7)
        kept.saved(state().copy(revision = 6))
        assertTrue(kept.row!!.behind)
        assertNotNull(GroupSendState.refreshReason(kept.row!!, now))
        // The fetch that reads 7 brings it level.
        kept.saved(state().copy(revision = 7))
        assertFalse(kept.row!!.behind)
        assertNull(GroupSendState.refreshReason(kept.row!!, now))
    }

    // --- a retry receipt for a sender-key message ---------------------------------------------

    @Test
    fun `a retry receipt is answered only for a member of the group as it now stands`() {
        assertTrue(GroupSendState.mayResendTo(state(), wren.toString()))
        // Behind (Wren may have been removed on the primary): refused until it is read again.
        assertFalse(GroupSendState.mayResendTo(state().copy(seenRevision = 8), wren.toString()))
        assertFalse(GroupSendState.mayResendTo(state(stale = true), wren.toString()))
        // Read again, without her: refused; we have left: refused.
        assertFalse(GroupSendState.mayResendTo(state(members = listOf(self, ada, tomas)).copy(revision = 8), wren.toString()))
        assertFalse(GroupSendState.mayResendTo(state(isMember = false), wren.toString()))
    }

    // --- two sends to one group --------------------------------------------------------------

    /**
     * Our key for one group and the record of who holds it, as the library's `sendGroupMessage`
     * uses them: hand the current key to everybody not recorded, then record them
     * (`markSenderKeySharedWith`), then encrypt with the current key. A rotation makes a new
     * key and forgets the record. Consistent means everybody recorded really has the current
     * key.
     */
    private class OurKey {
        var generation = 0
        val recorded = mutableSetOf<ServiceId>()
        val has = mutableMapOf<ServiceId, Int>()

        fun handOut(targets: List<ServiceId>): List<ServiceId> =
            targets.filter { it !in recorded }.onEach { has[it] = generation }

        fun record(given: List<ServiceId>) { recorded += given }

        fun rotate() { generation++; recorded.clear() }

        fun consistent(): Boolean = recorded.all { has[it] == generation }
    }

    @Test
    fun `a rotation in one send cannot fall inside another send's hand-out`() {
        val key = OurKey()
        val group = "ab-two-sends"
        val bHandedOut = java.util.concurrent.CountDownLatch(1)
        val aRotated = java.util.concurrent.CountDownLatch(1)
        var rotatedDuringB = true
        // B hands the key out and, before recording who got it, gives A every chance to rotate.
        val b = Thread {
            GroupSendLocks.withGroup(group) {
                val given = key.handOut(listOf(ada, tomas, wren))
                bHandedOut.countDown()
                rotatedDuringB = aRotated.await(300, TimeUnit.MILLISECONDS)
                key.record(given)
            }
        }
        // A finds our key too old and rotates it, then sends.
        val a = Thread {
            bHandedOut.await()
            GroupSendLocks.withGroup(group) {
                key.rotate()
                aRotated.countDown()
                key.record(key.handOut(listOf(ada, tomas, wren)))
            }
        }
        b.start(); a.start()
        b.join(5_000); a.join(5_000)
        assertFalse("A rotated while B was between hand-out and record", rotatedDuringB)
        assertTrue(key.consistent())
        assertEquals(1, key.generation)
        assertEquals(setOf(ada, tomas, wren), key.recorded)
    }

    @Test
    fun `without the lock the same interleaving records a key nobody was given`() {
        // The check above can fail: run the same two steps in the bad order, unlocked.
        val key = OurKey()
        val given = key.handOut(listOf(ada, tomas))
        key.rotate()
        key.record(given)
        assertFalse(key.consistent())
    }

    @Test
    fun `a send that waited while the group changed hands the key to nobody`() {
        val decided = state()
        assertTrue(GroupSendState.stillCurrent(decided, decided))
        // Wren removed by a fetch while this send waited: newer revision, key rotated.
        assertFalse(GroupSendState.stillCurrent(decided, decided.copy(revision = 8, members = decided.members - wren.toString())))
        assertFalse(GroupSendState.stillCurrent(decided, decided.copy(seenRevision = 8)))
        assertFalse(GroupSendState.stillCurrent(decided, decided.copy(isMember = false)))
        assertFalse(GroupSendState.stillCurrent(decided, null))
        // Then the route sends everybody one by one, and nobody by sender key.
        val io = FakeIo()
        GroupSendGuard.run { d ->
            GroupRoute(io).send(GroupSendState.split(listOf(ada, tomas, wren), decided) { false }, false, d, mutableSetOf())
        }
        assertTrue(io.senderKeyCalls.isEmpty())
        assertEquals(0, io.rotations)
    }
}
