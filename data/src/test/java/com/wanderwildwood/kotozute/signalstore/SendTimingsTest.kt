package com.wanderwildwood.kotozute.signalstore

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.locks.ReentrantLock

class SendTimingsTest {

    private var now = 1_000_000_000L
    private val emitted = mutableListOf<String>()
    private lateinit var savedClock: () -> Long
    private lateinit var savedEmit: (String) -> Unit

    private fun advance(ms: Long) {
        synchronized(this) { now += ms * 1_000_000L }
    }

    @Before
    fun setUp() {
        savedClock = SendTimings.clock
        savedEmit = SendTimings.emit
        SendTimings.resetForTest()
        SendTimings.clock = { synchronized(this) { now } }
        SendTimings.emit = { synchronized(emitted) { emitted += it } }
    }

    @After
    fun tearDown() {
        SendTimings.resetForTest()
        SendTimings.clock = savedClock
        SendTimings.emit = savedEmit
    }

    @Test
    fun stagesAppearInOrderAndAddUpToTheTotal() {
        val send = SendTimings.begin()
        send.kind(SendTimings.Kind.DIRECT)
        send.recipients(1)
        send.timestamp = 1764600000123L
        advance(5); send.lap(SendTimings.Stage.QUOTE)
        advance(10); send.lap(SendTimings.Stage.PREPARE)
        advance(40); send.lap(SendTimings.Stage.FILE)
        advance(3000); send.lap(SendTimings.Stage.NAME_GROUPS)
        send.network(SendTimings.Stage.SEND) {
            advance(100)
            SendTimings.libraryLine("[sendMessage][1764600000123] Sending a sent sync message to devices: [2, 3]")
            advance(50)
        }
        advance(7); send.lap(SendTimings.Stage.STATUS)
        val line = send.finish(SendTimings.Outcome.SENT)

        assertEquals(
            "MsgSendTiming #1 kind=direct recipients=1 total=3212ms quote=5ms prepare=10ms file=40ms " +
                "nameGroups=3000ms send=100ms(attempts=1,prekeys=0,retry409=0,retry410=0) transcript=50ms " +
                "status=7ms outcome=sent",
            line
        )
        assertEquals(listOf(line), emitted)
    }

    @Test
    fun theTapIsCountedAsTheFirstStage() {
        SendTimings.noteTap()
        advance(30)
        val send = SendTimings.begin()
        advance(2); send.lap(SendTimings.Stage.QUOTE)
        val line = send.finish(SendTimings.Outcome.SENT)
        assertTrue(line, line.contains(" total=32ms tapToWork=30ms quote=2ms "))
    }

    @Test
    fun anOldTapIsNotThisSends() {
        SendTimings.noteTap()
        advance(60_000)
        val line = SendTimings.begin().finish(SendTimings.Outcome.SENT)
        assertFalse(line, line.contains("tapToWork"))
    }

    @Test
    fun libraryLinesAreCountedForTheSendTheyName() {
        val a = SendTimings.begin().apply { timestamp = 1764600000001L; kind(SendTimings.Kind.SELF) }
        val b = SendTimings.begin().apply { timestamp = 1764600000002L; kind(SendTimings.Kind.DIRECT) }
        a.network(SendTimings.Stage.SEND) {
            SendTimings.libraryLine("[sendMessage][1764600000001] Handling mismatched devices. (x)")
            SendTimings.libraryLine("[sendMessage][1764600000001] Handling stale devices. (x)")
            SendTimings.libraryLine("[sendMessage][1764600000002] Handling mismatched devices. (x)")
            advance(10)
        }
        val lineA = a.finish(SendTimings.Outcome.SENT)
        val lineB = b.finish(SendTimings.Outcome.SENT)
        assertTrue(lineA, lineA.contains("send=10ms(attempts=3,prekeys=0,retry409=1,retry410=1)"))
        // b had no network stage of its own; its 409 went to its default stage.
        assertTrue(lineB, lineB.contains("send=0ms(attempts=2,prekeys=0,retry409=1,retry410=0)"))
        assertTrue(lineA, lineA.contains("kind=self"))
    }

    @Test
    fun aGroupSendSaysWhichRoutesRan() {
        val send = SendTimings.begin()
        send.kind(SendTimings.Kind.GROUP)
        send.recipients(5)
        send.network(SendTimings.Stage.SENDER_KEY) {
            SendTimings.libraryLine("[sendGroupMessage][0] Need to send the distribution message to 3 addresses.")
            advance(20)
        }
        send.oneByOne(2)
        send.network(SendTimings.Stage.ONE_BY_ONE) { advance(30) }
        val line = send.finish(SendTimings.Outcome.SENT)
        assertTrue(line, line.startsWith("MsgSendTiming #1 kind=group-mixed recipients=5 total=50ms "))
        assertTrue(line, line.contains("senderKeySend=20ms(attempts=1,prekeys=0,retry409=0,retry410=0,skdm=3)"))
        assertTrue(line, line.contains("oneByOneSend=30ms(attempts=1,prekeys=0,retry409=0,retry410=0,targets=2)"))
    }

    @Test
    fun aLongStageNamesWhatWasRunningBesideIt() {
        val send = SendTimings.begin()
        SendTimings.during(SendTimings.Activity.DRAIN) {
            advance(500)
            send.lap(SendTimings.Stage.FILE)
        }
        advance(500); send.lap(SendTimings.Stage.CONNECT)
        advance(10); send.lap(SendTimings.Stage.STATUS)
        val line = send.finish(SendTimings.Outcome.SENT)
        assertTrue(line, line.contains(" file=500ms(busy=drain) "))
        // Started while the drain ran: still named.
        assertTrue(line, line.contains(" connect=500ms(busy=drain) "))
        // Short: nothing said.
        assertTrue(line, line.contains(" status=10ms "))
    }

    @Test
    fun aWaitForTheStoreLockIsToldToTheSend() {
        val lock = ReentrantLock()
        val send = SendTimings.begin()
        lock.lock()
        val waiter = Thread { SendTimings.lockStore(lock, send); lock.unlock() }
        waiter.start()
        while (!lock.hasQueuedThreads()) Thread.sleep(1)
        advance(40)
        lock.unlock()
        waiter.join()
        val line = send.finish(SendTimings.Outcome.SENT)
        assertTrue(line, line.contains(" storeLockWait=40ms(n=1) "))
    }

    @Test
    fun anUncontendedLockCostsNothingAndSaysNothing() {
        val lock = ReentrantLock()
        val send = SendTimings.begin()
        SendTimings.lockStore(lock, send)
        assertTrue(lock.isHeldByCurrentThread)
        lock.unlock()
        assertFalse(send.finish(SendTimings.Outcome.SENT).contains("storeLockWait"))
    }

    @Test
    fun theLineCarriesOnlyTheAllowedFields() {
        val send = SendTimings.begin()
        send.kind(SendTimings.Kind.DIRECT)
        send.timestamp = 1764600000777L
        send.network(SendTimings.Stage.SEND) {
            // A library line names an address; only its kind may count, never its words.
            SendTimings.libraryLine("[sendMessage][1764600000777] Initializing prekey session for 1a2b3c4d-0000-4000-8000-000000000000.1")
            SendTimings.libraryLine("[1764600000777] Hit rate limit: +15550100123")
            advance(5)
        }
        send.count(SendTimings.Stage.NAME_GROUPS, SendTimings.Count.GROUPS, 6)
        val line = send.finish(SendTimings.Outcome.RATE_LIMITED)

        val field = "[A-Za-z0-9]+=\\d+ms(\\([A-Za-z0-9]+=[A-Za-z0-9+]+(,[A-Za-z0-9]+=[A-Za-z0-9+]+)*\\))?"
        val allowed = Regex(
            "MsgSendTiming #\\d+ kind=[a-z-]+( recipients=\\d+)? total=\\d+ms( $field)* outcome=[A-Za-z]+"
        )
        assertTrue(line, allowed.matches(line))
        assertFalse(line, line.contains("1764600000777"))
        assertFalse(line, line.contains("1a2b3c4d"))
        assertFalse(line, line.contains("555"))
        assertTrue(line, line.contains("prekeys=1"))
        assertTrue(line, line.contains("rateLimited=1"))
        assertTrue(line, line.endsWith(" outcome=rateLimited"))
    }

    @Test
    fun finishingTwiceWritesOneLine() {
        val send = SendTimings.begin()
        val first = send.finish(SendTimings.Outcome.SENT)
        val second = send.finish(SendTimings.Outcome.THREW)
        assertEquals(first, second)
        assertEquals(1, emitted.size)
    }

    @Test
    fun theLastTwentyAreKept() {
        repeat(25) { SendTimings.begin().finish(SendTimings.Outcome.SENT) }
        val kept = SendTimings.recent()
        assertEquals(SendTimings.KEPT, kept.size)
        assertTrue(kept.first(), kept.first().startsWith("MsgSendTiming #6 "))
        assertTrue(kept.last(), kept.last().startsWith("MsgSendTiming #25 "))
    }

    @Test
    fun aFinishedSendIsNoLongerThisThreads() {
        val send = SendTimings.begin()
        assertTrue(SendTimings.current() === send)
        send.finish(SendTimings.Outcome.SENT)
        assertTrue(SendTimings.current() == null)
    }

    @Test
    fun timestampsAreReadOnlyFromBrackets() {
        assertEquals(1764600000123L, SendTimings.LibraryEvent.timestampOf("[sendMessage][1764600000123] x"))
        assertEquals(1764600000123L, SendTimings.LibraryEvent.timestampOf("[1764600000123] x"))
        assertEquals(0L, SendTimings.LibraryEvent.timestampOf("[sendGroupMessage][0] x"))
        assertEquals(0L, SendTimings.LibraryEvent.timestampOf("no brackets 1764600000123"))
    }
}
