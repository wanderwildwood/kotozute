package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.signalstore.GroupRouteLedger.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.messages.SendMessageResult
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.internal.push.exceptions.InvalidUnidentifiedAccessHeaderException
import java.util.Optional
import java.util.UUID

/**
 * The group route counter: what it keeps, and that [GroupRoute] counts what really went, not
 * what was planned. Invented people only: Ada Whitlock, Tomas Reyes and a friend.
 */
class GroupRouteLedgerTest {

    private var stored = ""
    private var clock = 1_000L
    private fun ledger() = GroupRouteLedger(load = { stored }, keep = { stored = it }, now = { clock })

    private fun aci(n: Int) = ServiceId.ACI.from(UUID.fromString("00000000-0000-4000-8000-00000000000$n"))
    private val ada = aci(1)
    private val tomas = aci(2)
    private val wren = aci(3)

    // --- the ledger ---------------------------------------------------------------------------

    @Test
    fun `nothing yet reads as nothing`() {
        assertEquals(GroupRouteLedger.EMPTY, ledger().counts())
        assertEquals(0, ledger().counts().sends)
        stored = "garbage"
        assertEquals(GroupRouteLedger.EMPTY, ledger().counts())
    }

    @Test
    fun `each route, keys and rotations are counted and survive a new ledger`() {
        val l = ledger()
        l.sent(Route.SENDER_KEY)
        l.sent(Route.SENDER_KEY)
        l.sent(Route.SPLIT, "some members cannot take it")
        clock = 5_000L
        l.sent(Route.ONE_BY_ONE, "one member only")
        l.keysHandedOut(3)
        l.keysHandedOut(0)
        l.rotated()
        val c = ledger().counts()
        assertEquals(2, c.bySenderKey)
        assertEquals(1, c.split)
        assertEquals(1, c.oneByOne)
        assertEquals(4, c.sends)
        assertEquals(3, c.keysHandedOut)
        assertEquals(1, c.rotations)
        assertEquals("one member only", c.lastReason)
        assertEquals(5_000L, c.lastAt)
    }

    @Test
    fun `a send by sender key leaves the last reason alone`() {
        val l = ledger()
        l.sent(Route.ONE_BY_ONE, "switch on")
        clock = 9_000L
        l.sent(Route.SENDER_KEY, "ignored")
        assertEquals("switch on", l.counts().lastReason)
        assertEquals(1_000L, l.counts().lastAt)
    }

    @Test
    fun `a reason cannot carry a number or break the line`() {
        val l = ledger()
        l.sent(Route.ONE_BY_ONE, "refused 401|for +1 555 010 1234\n")
        val c = l.counts()
        assertEquals("refused ### for +# ### ### ####", c.lastReason)
        assertEquals(1, c.oneByOne)
    }

    @Test
    fun `cleared starts again`() {
        val l = ledger()
        l.sent(Route.SENDER_KEY)
        l.clear()
        assertEquals(GroupRouteLedger.EMPTY, l.counts())
    }

    // --- counted where the route is decided --------------------------------------------------

    private fun ok(who: ServiceId) = SendMessageResult.success(SignalServiceAddress(who), listOf(1), true, false, 10, Optional.empty())

    private class Io(
        val senderKeyThrows: Throwable? = null,
        val legacyThrows: Throwable? = null,
        val okFor: (ServiceId) -> SendMessageResult
    ) : GroupRoute.Io {
        override fun rotateIfOld() = Unit
        override fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult> {
            senderKeyThrows?.let { throw it }
            return targets.map(okFor).also(reached)
        }
        override fun legacy(targets: List<ServiceId>, recipientUpdate: Boolean, delivery: GroupSendGuard.Delivery): List<SendMessageResult> {
            legacyThrows?.let { throw it }
            return targets.map(okFor)
        }
        override fun markStale() = Unit
    }

    private fun route(
        split: GroupSendState.Split,
        io: Io = Io(okFor = ::ok),
        usable: Boolean = true,
        unusable: String = "endorsement unusable"
    ): List<Pair<Route, String>> {
        val seen = mutableListOf<Pair<Route, String>>()
        runCatching {
            GroupRoute(io) { r, why -> seen += r to why }
                .send(split, usable, GroupSendGuard.Delivery(), mutableSetOf(), unusable)
        }
        return seen
    }

    @Test
    fun `all by sender key is counted as sender key, with no reason`() {
        assertEquals(listOf(Route.SENDER_KEY to ""), route(GroupSendState.Split(listOf(ada, tomas), emptyList(), "t")))
    }

    @Test
    fun `some each way is counted as split`() {
        val split = GroupSendState.Split(listOf(ada, tomas), listOf(wren), "t", "some members cannot take it")
        assertEquals(listOf(Route.SPLIT to "some members cannot take it"), route(split))
    }

    @Test
    fun `the reason the split gave is the one counted when nobody goes by sender key`() {
        val s = GroupSendState.Stored(
            groupId = "ab", masterKey = ByteArray(32),
            distributionId = org.whispersystems.signalservice.api.push.DistributionId.from("11111111-2222-4333-8444-555555555555"),
            revision = 7, members = listOf(ada, tomas).map { it.toString() }, admins = emptySet(),
            announcementOnly = false, isMember = true, stale = false, endorsementsExpireAt = 5L,
            endorsements = mapOf(ada.toString() to byteArrayOf(1))
        )
        val oneMember = GroupSendState.split(listOf(ada), s.copy(members = listOf(ada.toString())), minTargets = 2) { false }
        assertEquals(listOf(Route.ONE_BY_ONE to "one member only"), route(oneMember))
        assertEquals(listOf(Route.ONE_BY_ONE to "switch on"), route(GroupSendState.split(listOf(ada, tomas), null) { false }))
        assertEquals(
            listOf(Route.ONE_BY_ONE to "no endorsement"),
            route(GroupSendState.split(listOf(ada, tomas), s.copy(endorsementsExpireAt = 0L)) { false })
        )
        assertEquals(listOf(Route.ONE_BY_ONE to "no other members"), route(GroupSendState.split(emptyList(), s) { false }))
    }

    @Test
    fun `a fallback after the decision is what is counted`() {
        val both = GroupSendState.Split(listOf(ada, tomas), emptyList(), "t")
        // The server refused the endorsements: one by one, counted as such, with its reason.
        assertEquals(
            listOf(Route.ONE_BY_ONE to "401"),
            route(both, Io(senderKeyThrows = InvalidUnidentifiedAccessHeaderException(), okFor = ::ok))
        )
        // The kept group moved while the send waited.
        assertEquals(listOf(Route.ONE_BY_ONE to "changed while waiting"), route(both, usable = false, unusable = "changed while waiting"))
    }

    @Test
    fun `a send that reached nobody is not counted`() {
        val split = GroupSendState.Split(emptyList(), listOf(ada), "t", "switch on")
        assertTrue(route(split, Io(legacyThrows = java.io.IOException("offline"), okFor = ::ok)).isEmpty())
    }
}
