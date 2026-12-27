package com.wanderwildwood.kotozute.signalstore

import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.whispersystems.signalservice.internal.push.GroupContextV2
import java.io.IOException
import java.util.UUID

/**
 * When an administrator's request to delete a group's messages is believed, and when it means
 * this phone. Everything here can only fail one of two ways, and deleting wrongly cannot be
 * undone, so most of these are about what must NOT delete.
 */
class GroupChangeDeleteDataTest {

    private val ada = ServiceId.ACI.from(UUID.randomUUID())
    private val tomas = ServiceId.ACI.from(UUID.randomUUID())
    private val self = ServiceId.ACI.from(UUID.randomUUID())

    private fun ServiceId.bytes(): ByteString = toByteArray().toByteString()

    private fun removal(vararg who: ServiceId, by: ServiceId = ada) =
        DecryptedGroupChange(editorServiceIdBytes = by.bytes(), deleteMembers = who.map { it.bytes() })

    private val ending = DecryptedGroupChange(editorServiceIdBytes = ada.bytes(), terminateGroup = true)

    private fun ask(vararg who: ServiceId, terminate: Boolean? = null) =
        GroupContextV2.DeleteData(memberAcis = who.map { it.bytes() }, terminate = terminate)

    private val never: () -> Boolean = { fail("asked for no reason"); false }

    // --- whether the request is believed ---

    @Test
    fun `an ending with the request from the one who ended it deletes`() {
        val read = GroupChangeDeleteData.applyFromPeer(ending, ada, ask(terminate = true))
        assertTrue(read.terminateGroupDeleteData)
        assertTrue(GroupChangeDeleteData.deletesOurs(read, self, never))
    }

    @Test
    fun `an ending without the request deletes nothing`() {
        for (asked in listOf(null, ask(), ask(terminate = false))) {
            val read = GroupChangeDeleteData.applyFromPeer(ending, ada, asked)
            assertFalse(read.terminateGroupDeleteData)
            assertFalse(GroupChangeDeleteData.deletesOurs(read, self, never))
        }
    }

    @Test
    fun `a request from anybody but the one who made the change is ignored`() {
        for (sender in listOf(tomas, null)) {
            val end = GroupChangeDeleteData.applyFromPeer(ending, sender, ask(terminate = true))
            assertFalse(end.terminateGroupDeleteData)
            assertTrue("the ending itself still counts", end.terminateGroup)
            val removed = GroupChangeDeleteData.applyFromPeer(removal(self), sender, ask(self))
            assertEquals(emptyList<ByteString>(), removed.deleteMembersDeleteData)
            assertFalse(GroupChangeDeleteData.deletesOurs(removed, self, never))
        }
    }

    @Test
    fun `a request to end what the change does not end is ignored`() {
        val read = GroupChangeDeleteData.applyFromPeer(removal(tomas), ada, ask(terminate = true))
        assertFalse(read.terminateGroupDeleteData)
        assertFalse(GroupChangeDeleteData.deletesOurs(read, self, never))
    }

    @Test
    fun `naming somebody the change does not remove is ignored`() {
        val read = GroupChangeDeleteData.applyFromPeer(removal(tomas), ada, ask(self, tomas))
        assertEquals(listOf(tomas.bytes()), read.deleteMembersDeleteData)
        assertFalse(GroupChangeDeleteData.deletesOurs(read, self, never))
    }

    @Test
    fun `leaving never deletes`() {
        val read = GroupChangeDeleteData.apply(removal(self, by = self), ask(self))
        assertEquals(emptyList<ByteString>(), read.deleteMembersDeleteData)
        assertFalse(GroupChangeDeleteData.deletesOurs(read, self, never))
    }

    @Test
    fun `a request already in the change is not taken from the change itself`() {
        // Only the message beside it can ask: what the change was decrypted with is dropped.
        val change = ending.newBuilder().terminateGroupDeleteData(true).build()
        assertFalse(GroupChangeDeleteData.applyFromPeer(change, ada, null).terminateGroupDeleteData)
    }

    // --- whether it means this phone ---

    @Test
    fun `our own removal deletes only while we are out of the group`() {
        val read = GroupChangeDeleteData.applyFromPeer(removal(self), ada, ask(self))
        assertTrue(GroupChangeDeleteData.deletesOurs(read, self) { false })
        assertFalse(GroupChangeDeleteData.deletesOurs(read, self) { true })
        assertFalse("nobody to compare with", GroupChangeDeleteData.deletesOurs(read, null, never))
    }

    @Test
    fun `somebody else's removal leaves ours alone`() {
        val read = GroupChangeDeleteData.applyFromPeer(removal(tomas), ada, ask(tomas))
        assertEquals(listOf(tomas.bytes()), read.deleteMembersDeleteData)
        assertFalse(GroupChangeDeleteData.deletesOurs(read, self, never))
    }

    // --- what is sent ---

    @Test
    fun `what is sent reads back as what was asked`() {
        val end = GroupChangeDeleteData.apply(ending, GroupEdit.End(deleteMessages = true).asksToDelete())
        val wire = GroupChangeDeleteData.toDeleteData(end)!!
        assertEquals(true, wire.terminate)
        assertTrue(GroupChangeDeleteData.applyFromPeer(ending, ada, wire).terminateGroupDeleteData)

        val removed = GroupChangeDeleteData.apply(
            removal(tomas), GroupEdit.Remove(tomas.toString(), deleteMessages = true).asksToDelete()
        )
        val names = GroupChangeDeleteData.toDeleteData(removed)!!
        assertEquals(listOf(tomas.bytes()), names.memberAcis)
        assertNull(names.terminate)
        assertEquals(
            listOf(tomas.bytes()),
            GroupChangeDeleteData.applyFromPeer(removal(tomas), ada, names).deleteMembersDeleteData
        )
    }

    @Test
    fun `without the choice nothing is asked for`() {
        assertNull(GroupEdit.End(deleteMessages = false).asksToDelete())
        assertNull(GroupEdit.Remove(tomas.toString()).asksToDelete())
        assertNull(GroupChangeDeleteData.toDeleteData(GroupChangeDeleteData.apply(ending, null)))
        assertNull(GroupChangeDeleteData.toDeleteData(GroupChangeDeleteData.apply(removal(tomas), null)))
        assertNull(GroupChangeDeleteData.toDeleteData(null))
    }

    // --- whether we are in the group again ---

    private fun kept(revision: Int, seen: Int = revision, isMember: Boolean = true, ended: Boolean = false) =
        KEPT.copy(revision = revision, seenRevision = seen, isMember = isMember, ended = ended)

    private val unasked: () -> SignalGroups.Outcome = { fail("the server was asked for no reason"); throw AssertionError() }

    @Test
    fun `the kept copy answers when it is of that change or before it`() {
        assertFalse("before it", GroupChangeDeleteData.stillAMember(kept(4), 5, unasked))
        assertFalse("of it", GroupChangeDeleteData.stillAMember(kept(5, isMember = false), 5, unasked))
        assertFalse("ended", GroupChangeDeleteData.stillAMember(kept(9, ended = true), 5, unasked))
    }

    @Test
    fun `an old removal sent again is checked with the server`() {
        for (state in listOf(kept(8), kept(4, seen = 8), null)) {
            assertFalse(GroupChangeDeleteData.stillAMember(state, 5) { SignalGroups.Outcome.NotAMember })
            assertFalse(GroupChangeDeleteData.stillAMember(state, 5) { SignalGroups.Outcome.Gone })
        }
    }

    @Test
    fun `when the server cannot be asked nothing is decided`() {
        try {
            GroupChangeDeleteData.stillAMember(null, 5) { SignalGroups.Outcome.Unknown("no connection") }
            fail("it guessed")
        } catch (expected: IOException) {
            // Kept and tried again.
        }
    }

    private companion object {
        val KEPT = GroupSendState.Stored(
            groupId = "ab", masterKey = ByteArray(32),
            distributionId = org.whispersystems.signalservice.api.push.DistributionId.from(UUID.randomUUID()),
            revision = 1, members = emptyList(), admins = emptySet(), announcementOnly = false, isMember = true,
            stale = false, endorsementsExpireAt = 0L, endorsements = emptyMap()
        )
    }
}
