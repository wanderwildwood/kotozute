package com.wanderwildwood.kotozute.feature.desktopsync

import com.wanderwildwood.kotozute.model.SignalMessage
import com.wanderwildwood.kotozute.repository.SignalRepository.GroupInfo
import com.wanderwildwood.kotozute.repository.SignalRepository.GroupMember
import com.wanderwildwood.kotozute.signalstore.Polls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the page is told about polls, edits and groups. */
class SignalRoutesTest {

    private val now = 1_800_000_000_000L
    private fun message(change: SignalMessage.() -> Unit = {}) = SignalMessage().apply {
        id = "m1"; outgoing = true; date = now - 60_000; body = "See you at the ferry"
        sendState = SignalMessage.SEND_SENT; change()
    }

    @Test
    fun `only our own sent words can be edited`() {
        assertTrue(message().editableNow(now))
        assertFalse(message { outgoing = false }.editableNow(now))
        assertFalse(message { body = " " }.editableNow(now))
        assertFalse(message { sendState = SignalMessage.SEND_FAILED }.editableNow(now))
        assertFalse(message { id = "call:7" }.editableNow(now))
        assertFalse(message { update = true }.editableNow(now))
        assertFalse(message { poll = Polls.encode(Polls.create("Tea?", false, listOf("Yes", "No"))!!) }.editableNow(now))
        assertFalse(message { date = now - 40L * 24 * 60 * 60 * 1000 }.editableNow(now))
    }

    @Test
    fun `a poll carries its count, our votes, and who may end it`() {
        var poll = Polls.create("Which day?", true, listOf("Friday", "Saturday"))!!
        poll = Polls.vote(poll, "ada", 1, listOf(1))!!
        poll = Polls.vote(poll, "tomas", 1, listOf(0, 1))!!
        val json = pollJson(Polls.encode(poll), outgoing = true, mine = listOf(1))!!
        val options = json.getJSONArray("options")
        assertEquals(1, options.getJSONObject(0).getInt("votes"))
        assertEquals(2, options.getJSONObject(1).getInt("votes"))
        assertFalse(options.getJSONObject(0).getBoolean("mine"))
        assertTrue(options.getJSONObject(1).getBoolean("mine"))
        assertTrue(json.getBoolean("canEnd"))
        assertFalse(pollJson(Polls.encode(Polls.end(poll)), true, emptyList())!!.getBoolean("canEnd"))
        assertFalse(pollJson(Polls.encode(poll), false, emptyList())!!.getBoolean("canEnd"))
        assertNull(pollJson("", true, emptyList()))
    }

    private fun group(selfAdmin: Boolean, vararg others: Boolean) = GroupInfo(
        "Ferry crew", "",
        listOf(GroupMember("me", "You", selfAdmin, true)) + others.mapIndexed { i, admin -> GroupMember("p$i", "P$i", admin) },
        emptyList(), emptyList(), selfAdmin, false, false, false, false, "OFF", null
    )

    @Test
    fun `the last admin names the next before leaving`() {
        assertTrue(mustChooseAdmin(group(true, false, false)))
        assertFalse(mustChooseAdmin(group(true, true, false)))
        assertFalse(mustChooseAdmin(group(false, true)))
        assertFalse(mustChooseAdmin(group(true)))
    }
}
