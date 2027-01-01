package com.wanderwildwood.kotozute.moving

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MovingReplyTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    @Test fun `a car is moving and a walk is not`() {
        assertTrue(MovingReply.isMoving(true, 13f, 8f, 1f))
        assertFalse(MovingReply.isMoving(true, 1.4f, 8f, 0.5f))
        assertFalse(MovingReply.isMoving(false, 13f, 8f, null))
    }

    @Test fun `a poor position is not believed`() {
        assertFalse(MovingReply.isMoving(true, 13f, 400f, null))
        assertFalse(MovingReply.isMoving(true, 13f, 20f, 9f))
        assertTrue(MovingReply.isMoving(true, 13f, null, null))
    }

    @Test fun `a person is answered once an hour`() {
        val log = MovingReply.noteAnswered("", "text:4", now)
        assertTrue(MovingReply.answeredLately(log, "text:4", now + 59 * minute))
        assertFalse(MovingReply.answeredLately(log, "text:4", now + 60 * minute))
        assertFalse(MovingReply.answeredLately(log, "text:41", now))
    }

    @Test fun `the log forgets what is over an hour old`() {
        val log = MovingReply.noteAnswered(MovingReply.noteAnswered("", "a", now), "b", now + 61 * minute)
        assertFalse(log.contains(" a"))
        assertTrue(MovingReply.answeredLately(log, "b", now + 62 * minute))
    }

    @Test fun `an old message is not answered`() {
        assertTrue(MovingReply.isFresh(now - 9 * minute, now))
        assertFalse(MovingReply.isFresh(now - 11 * minute, now))
    }

    @Test fun `standing still is not asked about at every message`() {
        assertFalse(MovingReply.mayLook(now - minute, now))
        assertTrue(MovingReply.mayLook(now - 3 * minute, now))
        // The clock went back: a time still to come must not block it.
        assertTrue(MovingReply.mayLook(now + 90 * minute, now))
    }

    @Test fun `only the message sent this way is marked`() {
        var log = MovingReply.noteSent("", "direct:x", now)
        assertTrue(MovingReply.wasSentByItself(log, "direct:x", now))
        assertFalse(MovingReply.wasSentByItself(log, "direct:x", now + 1))
        assertFalse(MovingReply.wasSentByItself(log, "direct:y", now))
        repeat(250) { log = MovingReply.noteSent(log, "k", now + it) }
        assertFalse(MovingReply.wasSentByItself(log, "direct:x", now))
    }
}
