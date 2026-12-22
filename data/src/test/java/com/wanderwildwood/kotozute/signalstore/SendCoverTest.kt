package com.wanderwildwood.kotozute.signalstore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The cover must outlast every send, end after the last, and never get in the way of one. */
class SendCoverTest {

    private val log = mutableListOf<String>()
    private val waiting = ArrayDeque<() -> Unit>()
    private val cover = SendCover(
        start = { log += "start" },
        stop = { log += "stop" },
        later = { waiting.addLast(it) }
    )

    private fun waitOver() {
        while (waiting.isNotEmpty()) waiting.removeFirst()()
    }

    @Test
    fun `it is up before the send and down only after it`() {
        val sentAt = cover.during { log += "send"; 7L }
        assertEquals(7L, sentAt)
        assertEquals(listOf("start", "send"), log)
        waitOver()
        assertEquals(listOf("start", "send", "stop"), log)
    }

    @Test
    fun `one send ending does not uncover another`() {
        cover.during {
            cover.during { }
            waitOver()
            assertEquals(false, "stop" in log)
        }
        waitOver()
        assertEquals(1, log.count { it == "stop" })
    }

    @Test
    fun `a send begun before the wait is over keeps it up`() {
        cover.during { }
        cover.during {
            waitOver()
            assertEquals(false, "stop" in log)
        }
        waitOver()
        assertEquals("stop", log.last())
    }

    @Test
    fun `a failed send is thrown on as it was, and still ends the cover`() {
        assertThrows(IllegalStateException::class.java) {
            cover.during<Unit> { throw IllegalStateException("no connection") }
        }
        waitOver()
        assertEquals(listOf("start", "stop"), log)
    }

    @Test
    fun `a refused start does not stop the send, which runs once`() {
        var sends = 0
        val refused = SendCover(
            start = { throw IllegalStateException("not from the background") },
            stop = {},
            later = { it() }
        )
        refused.during { sends++ }
        assertEquals(1, sends)
    }
}
