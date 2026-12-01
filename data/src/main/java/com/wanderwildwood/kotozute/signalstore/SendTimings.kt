package com.wanderwildwood.kotozute.signalstore

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.locks.ReentrantLock

/**
 * Where the time of one Signal send goes, said in one log line when the send settles.
 *
 * A measurement, not a feature: some sends sat on "Sending..." for fifteen to thirty-seven
 * seconds where most settle in four or five, and a release build drops every Timber line, so
 * nothing on the phone said which step was slow. This is always compiled and goes out through
 * `android.util.Log`, which no rule in this repository strips, under the tag [TAG]:
 *
 *     adb logcat -s MsgSendTiming
 *
 * ⛔ **The line carries no content, no names, no numbers and no ids.** Only a counter local to
 * this process, the kind of send, stage names and counts from the fixed lists below, times in
 * milliseconds and an outcome word. Nothing a caller passes in is ever printed: stages, counts,
 * activities and outcomes are enums, and the only numbers are durations and counts.
 *
 * How the line reads: stages appear in the order they first happened, each with the
 * milliseconds spent in it since the stage before it ended, so they add up to `total`.
 * Brackets after a stage hold its counts and, where it took 200 ms or more, `busy=` naming the
 * background work (a receive drain, filing, a resend round...) that was running at its start
 * or end. `socketUpAt` is when the chat socket said it was connected, counted from the start;
 * `storeLockWait` is time spent waiting for the protocol store's lock, already inside the stage
 * times, with what was running when the wait began.
 *
 * The last [KEPT] lines are also kept in memory ([recent]) so a screen could show them later.
 */
object SendTimings {

    const val TAG = "MsgSendTiming"
    const val KEPT = 20

    /** A stage at least this long says what else was running. */
    private const val BUSY_NOTE_NS = 200_000_000L

    /** A tap older than this is not this send's: the send came from somewhere else. */
    private const val TAP_FRESH_NS = 10_000_000_000L

    enum class Kind(val label: String) {
        UNKNOWN("unknown"),
        SELF("self"),
        DIRECT("direct"),
        /** Resolved when the line is written, from which routes ran. */
        GROUP("group")
    }

    /** The steps of a send, roughly in the order they happen. */
    enum class Stage(val label: String) {
        TAP("tapToWork"),
        QUOTE("quote"),
        PREPARE("prepare"),
        MENTION_NAMES("mentionNames"),
        OUTBOX("outbox"),
        FILE("file"),
        RESTORED("restored"),
        MERGE_THREADS("mergeThreads"),
        NUMBERS_STATE("numbersAndState"),
        RENAME("rename"),
        NAME_GROUPS("nameGroups"),
        CHECK("check"),
        CONNECT("connect"),
        GROUP_READ("groupRead"),
        MEMBER_NAMES("memberNames"),
        KEYS_FRESH("keysFresh"),
        CERTIFICATE("certificate"),
        SENDER_BUILD("senderBuild"),
        ACCESS("access"),
        SPLIT("split"),
        ENDORSE("endorse"),
        GROUP_LOCK("groupLock"),
        ROTATE("rotate"),
        SEND("send"),
        SENDER_KEY("senderKeySend"),
        ONE_BY_ONE("oneByOneSend"),
        TRANSCRIPT("transcript"),
        AFTER("after"),
        STATUS("status"),
        SETTLE("settle"),
        FAILED("failed")
    }

    /** Counts, each shown in the brackets of a stage. */
    enum class Count(val label: String) {
        GROUPS("groups"),
        FETCHED("fetched"),
        NAMED("named"),
        SOCKET_WAS_UP("socketWasUp"),
        CERT_FETCHED("fetched"),
        GROUP_FETCHED("fetched"),
        TARGETS("targets"),
        SKDM("skdm"),
        ATTEMPTS("attempts"),
        PREKEYS("prekeys"),
        RETRY_409("retry409"),
        RETRY_410("retry410"),
        SESSION_RETRY("sessionRetry"),
        ATTEMPT_FAILED("attemptFailed"),
        RATE_LIMITED("rateLimited")
    }

    /** Background work that can hold a lock, the Realm write lock or the socket while a send waits. */
    enum class Activity(val label: String) {
        DRAIN("drain"),
        INGEST("ingest"),
        RESENDS("resends"),
        OWED_TRANSCRIPTS("owedTranscripts"),
        NULL_MESSAGE("nullMessage"),
        PREKEYS("preKeys"),
        STORAGE("storage"),
        OTHER_SEND("otherSend")
    }

    enum class Outcome(val label: String) {
        SENT("sent"),
        SENT_NOT_FILED("sentNotFiled"),
        NOT_SENT("notSent"),
        REFUSED("refused"),
        IDENTITY("identity"),
        RATE_LIMITED("rateLimited"),
        PROOF("proofRequired"),
        NETWORK("network"),
        THREW("threw")
    }

    private val STAGES = Stage.values()
    private val COUNTS = Count.values()
    private val ACTIVITIES = Activity.values()
    private val NETWORK_STAGES = setOf(Stage.SEND, Stage.SENDER_KEY, Stage.ONE_BY_ONE)

    /** Monotonic nanoseconds. Replaced only by tests. */
    @Volatile
    internal var clock: () -> Long = System::nanoTime

    /** Where a finished line goes. Replaced only by tests; `android.util.Log` is a stub on the JVM. */
    @Volatile
    internal var emit: (String) -> Unit = { line -> runCatching { android.util.Log.i(TAG, line) } }

    private val counter = AtomicInteger()
    private val current = ThreadLocal<Send?>()
    private val running: MutableSet<Send> = ConcurrentHashMap.newKeySet()
    private val activities = AtomicIntegerArray(ACTIVITIES.size)
    private val kept = ArrayDeque<String>()

    @Volatile
    private var tapAt = 0L

    /** The send button was pressed; the next [begin] on any thread counts from here. */
    fun noteTap() {
        tapAt = clock()
    }

    /**
     * A send starts on this thread. Pair with [Send.finish] in a finally. Marks made deeper down
     * on the same thread find it through [current].
     */
    fun begin(kind: Kind = Kind.UNKNOWN): Send {
        // The service layer's lines about retries and pre keys reach [libraryLine] only once
        // its logger is installed; installing it forwards nothing anywhere else.
        runCatching { SignalServiceLog.forTimings() }
        val now = clock()
        val tap = tapAt
        tapAt = 0L
        val fromTap = tap != 0L && now - tap in 0..TAP_FRESH_NS
        val send = Send(counter.incrementAndGet(), if (fromTap) tap else now, kind)
        if (fromTap) send.lap(Stage.TAP)
        if (running.isNotEmpty()) send.noteOtherSend()
        current.set(send)
        running += send
        return send
    }

    /** The send this thread is doing, or null. */
    fun current(): Send? = current.get()

    /** The last [KEPT] lines, oldest first. */
    fun recent(): List<String> = synchronized(kept) { kept.toList() }

    fun enter(activity: Activity) {
        activities.incrementAndGet(activity.ordinal)
    }

    fun leave(activity: Activity) {
        activities.decrementAndGet(activity.ordinal)
    }

    /** Runs [block] marked as [activity], so a slow send can say it was running. */
    inline fun <T> during(activity: Activity, block: () -> T): T {
        enter(activity)
        try {
            return block()
        } finally {
            leave(activity)
        }
    }

    internal fun busyMask(): Int {
        var mask = 0
        for (i in ACTIVITIES.indices) if (activities.get(i) > 0) mask = mask or (1 shl i)
        if (running.size > 1) mask = mask or (1 shl Activity.OTHER_SEND.ordinal)
        return mask
    }

    /**
     * Takes the protocol store's lock, and when somebody else holds it, says how long the wait
     * was to [send] -- this thread's send when none is named. `tryLock` first, so the common,
     * uncontended path costs nothing more than before; a non-fair lock's `lock()` tries exactly
     * the same barge first, so who gets the lock is unchanged.
     */
    fun lockStore(lock: ReentrantLock, send: Send? = null) {
        if (lock.tryLock()) return
        val waiter = send ?: current.get()
        if (waiter == null) {
            lock.lock()
            return
        }
        val mask = busyMask()
        val t0 = clock()
        lock.lock()
        waiter.lockWaited(clock() - t0, mask)
    }

    /**
     * A line the Signal service layer logged. Only the few that say where a send's time goes
     * are read, and they are counted, never kept or printed.
     */
    fun libraryLine(message: String?) {
        if (message == null || running.isEmpty()) return
        val event = LibraryEvent.of(message) ?: return
        val ts = LibraryEvent.timestampOf(message)
        val send = (if (ts > 0L) running.firstOrNull { it.timestamp == ts } else null)
            ?: current.get()
            ?: running.singleOrNull()
            ?: return
        send.library(event, if (event == LibraryEvent.SKDM) LibraryEvent.numberAfter(message, "message to ") else 1)
    }

    private fun finished(send: Send, line: String) {
        running -= send
        if (current.get() === send) current.remove()
        synchronized(kept) {
            kept.addLast(line)
            while (kept.size > KEPT) kept.removeFirst()
        }
        emit(line)
    }

    internal fun resetForTest() {
        counter.set(0)
        running.clear()
        current.remove()
        tapAt = 0L
        for (i in ACTIVITIES.indices) activities.set(i, 0)
        synchronized(kept) { kept.clear() }
    }

    /** The service layer's lines this reads, by the words upstream's sender logs. */
    internal enum class LibraryEvent(private val phrases: List<String>) {
        TRANSCRIPT_START(listOf("Sending a sent sync message")),
        RETRY_409(listOf("Handling mismatched devices")),
        RETRY_410(listOf("Handling stale devices")),
        PREKEY(listOf("Initializing prekey session for")),
        SESSION_RETRY(listOf("No session mid-send", "Session was invalidated mid-send", "Session still invalid after retry")),
        ATTEMPT_FAILED(listOf("Attempt failed (i =")),
        RATE_LIMITED(listOf("Hit rate limit", "Rate limited fetching prekeys")),
        SKDM(listOf("Need to send the distribution message to"));

        companion object {
            private val ALL = values()

            fun of(message: String): LibraryEvent? = ALL.firstOrNull { e -> e.phrases.any { message.contains(it) } }

            /** The first bracketed run of at least ten digits: the message timestamp upstream prints. */
            fun timestampOf(message: String): Long {
                var i = message.indexOf('[')
                while (i >= 0 && i < message.length - 1) {
                    var j = i + 1
                    while (j < message.length && message[j].isDigit()) j++
                    if (j < message.length && message[j] == ']' && j - i - 1 >= 10) {
                        return message.substring(i + 1, j).toLongOrNull() ?: 0L
                    }
                    i = message.indexOf('[', i + 1)
                }
                return 0L
            }

            fun numberAfter(message: String, after: String): Int {
                val at = message.indexOf(after)
                if (at < 0) return 1
                var j = at + after.length
                val start = j
                while (j < message.length && message[j].isDigit()) j++
                return message.substring(start, j).toIntOrNull() ?: 1
            }
        }
    }

    /** One send's stages. Every method is safe from any thread. */
    class Send internal constructor(
        val number: Int,
        private val startedAt: Long,
        @Volatile private var kind: Kind
    ) {
        /** The message's timestamp, so the service layer's lines can be matched to it. */
        @Volatile
        var timestamp: Long = 0L

        private val stageNs = LongArray(SendTimings.STAGES.size)
        private val stageOrder = IntArray(SendTimings.STAGES.size)
        private val stageBusy = IntArray(SendTimings.STAGES.size)
        private val counts = IntArray(SendTimings.STAGES.size * SendTimings.COUNTS.size)
        private var seq = 0
        private var lastLap = startedAt
        private var lastMask = SendTimings.busyMask()
        private var recipients = -1
        private var socketUpAt = -1L
        private var lockWaitNs = 0L
        private var lockWaits = 0
        private var lockBusy = 0
        private var phase: Stage? = null
        private var transcriptStarted = false
        private var senderKeyRan = false
        private var oneByOneTargets = 0
        private var line: String? = null

        @Synchronized
        fun kind(kind: Kind) {
            this.kind = kind
        }

        @Synchronized
        fun recipients(n: Int) {
            recipients = n
        }

        /** The time since the last lap belongs to [stage]. */
        @Synchronized
        fun lap(stage: Stage) {
            val now = SendTimings.clock()
            val mask = SendTimings.busyMask()
            val spent = now - lastLap
            stageNs[stage.ordinal] += spent
            if (stageOrder[stage.ordinal] == 0) stageOrder[stage.ordinal] = ++seq
            if (spent >= SendTimings.BUSY_NOTE_NS) stageBusy[stage.ordinal] = stageBusy[stage.ordinal] or lastMask or mask
            lastLap = now
            lastMask = mask
        }

        @Synchronized
        fun count(stage: Stage, count: Count, n: Int = 1) {
            counts[stage.ordinal * SendTimings.COUNTS.size + count.ordinal] += n
            if (stageOrder[stage.ordinal] == 0) stageOrder[stage.ordinal] = ++seq
        }

        /** The chat socket said it was up: noted once, as time since the start. */
        @Synchronized
        fun socketUp() {
            if (socketUpAt < 0) socketUpAt = SendTimings.clock() - startedAt
        }

        /**
         * Runs a request to the network as [stage]. A transcript to this account's other
         * devices that the library starts inside it is split off as [Stage.TRANSCRIPT].
         */
        inline fun <T> network(stage: Stage, block: () -> T): T {
            enterNetwork(stage)
            try {
                return block()
            } finally {
                leaveNetwork()
            }
        }

        @Synchronized
        @PublishedApi
        internal fun enterNetwork(stage: Stage) {
            // No lap here: whatever ran since the last one is counted to [stage]. Callers lap
            // the step before it themselves.
            phase = stage
            transcriptStarted = false
            if (stage == Stage.SENDER_KEY) senderKeyRan = true
        }

        @Synchronized
        @PublishedApi
        internal fun leaveNetwork() {
            val stage = phase ?: return
            lap(if (transcriptStarted) Stage.TRANSCRIPT else stage)
            phase = null
            transcriptStarted = false
        }

        @Synchronized
        fun oneByOne(targets: Int) {
            oneByOneTargets += targets
        }

        @Synchronized
        internal fun noteOtherSend() {
            lastMask = lastMask or (1 shl Activity.OTHER_SEND.ordinal)
        }

        @Synchronized
        internal fun lockWaited(ns: Long, mask: Int) {
            lockWaitNs += ns
            lockWaits++
            lockBusy = lockBusy or mask
        }

        @Synchronized
        internal fun library(event: LibraryEvent, n: Int) {
            val stage = if (transcriptStarted) Stage.TRANSCRIPT else phase ?: Stage.SEND
            when (event) {
                LibraryEvent.TRANSCRIPT_START -> {
                    val p = phase
                    if (p != null && !transcriptStarted) {
                        lap(p)
                        transcriptStarted = true
                    }
                }
                LibraryEvent.RETRY_409 -> count(stage, Count.RETRY_409)
                LibraryEvent.RETRY_410 -> count(stage, Count.RETRY_410)
                LibraryEvent.PREKEY -> count(stage, Count.PREKEYS)
                LibraryEvent.SESSION_RETRY -> count(stage, Count.SESSION_RETRY)
                LibraryEvent.ATTEMPT_FAILED -> count(stage, Count.ATTEMPT_FAILED)
                LibraryEvent.RATE_LIMITED -> count(stage, Count.RATE_LIMITED)
                LibraryEvent.SKDM -> count(stage, Count.SKDM, n)
            }
        }

        /**
         * The send has settled: the line is written, kept and logged once. Later calls return
         * the same line and do nothing else.
         */
        fun finish(outcome: Outcome): String {
            val text = synchronized(this) {
                line?.let { return it }
                format(outcome).also { line = it }
            }
            SendTimings.finished(this, text)
            return text
        }

        private fun kindLabel(): String = when (kind) {
            Kind.GROUP -> when {
                senderKeyRan && oneByOneTargets > 0 -> "group-mixed"
                senderKeyRan -> "group-senderkey"
                else -> "group-onebyone"
            }
            else -> kind.label
        }

        private fun format(outcome: Outcome): String {
            val total = (SendTimings.clock() - startedAt).ms()
            val sb = StringBuilder(256)
            sb.append(TAG).append(" #").append(number)
                .append(" kind=").append(kindLabel())
            if (recipients >= 0) sb.append(" recipients=").append(recipients)
            sb.append(" total=").append(total).append("ms")
            SendTimings.STAGES.filter { stageOrder[it.ordinal] > 0 }
                .sortedBy { stageOrder[it.ordinal] }
                .forEach { stage ->
                    sb.append(' ').append(stage.label).append('=').append(stageNs[stage.ordinal].ms()).append("ms")
                    val parts = mutableListOf<String>()
                    val base = stage.ordinal * SendTimings.COUNTS.size
                    if (stage in SendTimings.NETWORK_STAGES) {
                        val retries = counts[base + Count.RETRY_409.ordinal] + counts[base + Count.RETRY_410.ordinal] +
                            counts[base + Count.SESSION_RETRY.ordinal] + counts[base + Count.ATTEMPT_FAILED.ordinal]
                        parts += "${Count.ATTEMPTS.label}=${1 + retries}"
                        parts += "${Count.PREKEYS.label}=${counts[base + Count.PREKEYS.ordinal]}"
                        parts += "${Count.RETRY_409.label}=${counts[base + Count.RETRY_409.ordinal]}"
                        parts += "${Count.RETRY_410.label}=${counts[base + Count.RETRY_410.ordinal]}"
                    }
                    SendTimings.COUNTS.forEach { c ->
                        val v = counts[base + c.ordinal]
                        val shown = stage in SendTimings.NETWORK_STAGES &&
                            (c == Count.PREKEYS || c == Count.RETRY_409 || c == Count.RETRY_410)
                        if (v != 0 && !shown) parts += "${c.label}=$v"
                    }
                    if (stage == Stage.ONE_BY_ONE && oneByOneTargets > 0) parts += "${Count.TARGETS.label}=$oneByOneTargets"
                    busyLabel(stageBusy[stage.ordinal])?.let { parts += "busy=$it" }
                    if (parts.isNotEmpty()) sb.append('(').append(parts.joinToString(",")).append(')')
                }
            if (socketUpAt >= 0) sb.append(" socketUpAt=").append(socketUpAt.ms()).append("ms")
            if (lockWaits > 0) {
                sb.append(" storeLockWait=").append(lockWaitNs.ms()).append("ms(n=").append(lockWaits)
                busyLabel(lockBusy)?.let { sb.append(",busy=").append(it) }
                sb.append(')')
            }
            sb.append(" outcome=").append(outcome.label)
            return sb.toString()
        }

        private fun busyLabel(mask: Int): String? {
            if (mask == 0) return null
            return SendTimings.ACTIVITIES.filter { mask and (1 shl it.ordinal) != 0 }.joinToString("+") { it.label }
        }

        private fun Long.ms(): Long = this / 1_000_000L
    }
}
