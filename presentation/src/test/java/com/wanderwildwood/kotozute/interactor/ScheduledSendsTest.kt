package com.wanderwildwood.kotozute.interactor

import io.reactivex.Flowable
import io.reactivex.processors.PublishProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The alarm, the catch-up and Send now can all reach a due message; only one may send it. */
class ScheduledSendsTest {

    private val tenOClock = 1_900_000_000_000L

    /** The schedule: id to time. A send reads its row, sends, and deletes the row. */
    private val rows = HashMap<Long, Long>()
    private val sent = ArrayList<Pair<Long, Long>>()

    private fun send(id: Long): Flowable<*> = ScheduledSends.once(id) {
        Flowable.fromCallable {
            rows[id]?.let { date ->
                sent.add(id to date)
                rows.remove(id)
            }
            true
        }
    }

    @Test
    fun `a second caller does nothing while the first is sending`() {
        val first = PublishProcessor.create<Any>()
        var tries = 0
        val running = ScheduledSends.once(41) { tries++; first }.test()

        ScheduledSends.once(41) { tries++; Flowable.just(true) }.test().assertNoValues().assertComplete()
        assertEquals(1, tries)

        first.onComplete()
        running.assertComplete()
    }

    @Test
    fun `another message is not held up by one being sent`() {
        val first = PublishProcessor.create<Any>()
        ScheduledSends.once(42) { first }.test()
        rows[43] = tenOClock
        send(43).test().assertComplete()
        assertEquals(listOf(43L to tenOClock), sent)
        first.onComplete()
    }

    @Test
    fun `a second caller after the send finds no row`() {
        rows[44] = tenOClock
        send(44).test().assertComplete()
        send(44).test().assertComplete()
        assertEquals(listOf(44L to tenOClock), sent)
    }

    @Test
    fun `same id and same time after the first was sent and deleted can be claimed again`() {
        rows[0] = tenOClock
        send(0).test().assertComplete()
        assertTrue(rows.isEmpty())

        rows[0] = tenOClock
        send(0).test().assertComplete()
        assertEquals(listOf(0L to tenOClock, 0L to tenOClock), sent)
    }

    @Test
    fun `a send that failed can be tried again`() {
        ScheduledSends.once(45) { Flowable.error<Any>(IllegalStateException("no signal")) }
            .test().assertError(IllegalStateException::class.java)
        rows[45] = tenOClock
        send(45).test().assertComplete()
        assertEquals(listOf(45L to tenOClock), sent)
    }

    @Test
    fun `nothing is claimed until the send is subscribed to`() {
        rows[46] = tenOClock
        send(46)
        send(46).test().assertComplete()
        assertEquals(listOf(46L to tenOClock), sent)
    }
}
