package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.GroupRouteCounts

/**
 * Which way this phone's group sends really went: by sender key, one by one, or split (some
 * members each way), how many devices were handed our sender key, how often our key was
 * replaced, and the last reason a send went one by one.
 *
 * Sender keys could not be proven on a real group before release, and a release build logs
 * nothing, so this is how a phone says what its group sends did. Counted where the route is
 * decided and the library has answered ([GroupRoute.send]), where the key is handed out
 * ([SignalSender]) and where it is replaced ([GroupSendStateStore.rotate]): what happened,
 * not what was planned.
 *
 * ⚠ Counts and short machine reasons only. No message text, nobody it went to, no number, no
 * name: this is written to the preferences and shown on screen.
 *
 * Persisted through [load] and [keep] as one short line, as [SentCopyLedger] is.
 */
class GroupRouteLedger(
    private val load: () -> String,
    private val keep: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis
) {

    /** How one group send went. */
    enum class Route {
        /** Every member reached went by sender key. */
        SENDER_KEY,

        /** Every member one by one (or nobody to send to but this account's other devices). */
        ONE_BY_ONE,

        /** Some members by sender key, the rest one by one. */
        SPLIT
    }

    /** One send went by [route]; [reason] is why anybody went one by one, blank when nobody did. */
    @Synchronized
    fun sent(route: Route, reason: String = "") {
        val c = counts()
        val counted = when (route) {
            Route.SENDER_KEY -> c.copy(bySenderKey = c.bySenderKey + 1)
            Route.ONE_BY_ONE -> c.copy(oneByOne = c.oneByOne + 1)
            Route.SPLIT -> c.copy(split = c.split + 1)
        }
        val why = SentCopyLedger.clean(reason)
        val next = if (route != Route.SENDER_KEY && why.isNotBlank()) {
            counted.copy(lastReason = why, lastAt = now())
        } else {
            counted
        }
        runCatching { keep(encode(next)) }
    }

    /** Our sender key was handed to [devices] more devices. */
    @Synchronized
    fun keysHandedOut(devices: Int) {
        if (devices <= 0) return
        val c = counts()
        runCatching { keep(encode(c.copy(keysHandedOut = c.keysHandedOut + devices))) }
    }

    /** Our sender key for a group was replaced. */
    @Synchronized
    fun rotated() {
        val c = counts()
        runCatching { keep(encode(c.copy(rotations = c.rotations + 1))) }
    }

    @Synchronized
    fun counts(): GroupRouteCounts = decode(runCatching { load() }.getOrDefault(""))

    /** Starts again from nothing; for a phone unlinked and linked afresh. */
    @Synchronized
    fun clear() {
        runCatching { keep("") }
    }

    companion object {
        private const val SEPARATOR = '|'
        private const val FIELDS = 7

        val EMPTY = GroupRouteCounts(0, 0, 0, 0, 0, "", 0L)

        internal fun encode(c: GroupRouteCounts): String = listOf(
            c.bySenderKey, c.oneByOne, c.split, c.keysHandedOut, c.rotations, c.lastAt, c.lastReason
        ).joinToString(SEPARATOR.toString())

        /** Whatever is unreadable reads as nothing yet, never as a failure. */
        internal fun decode(line: String): GroupRouteCounts {
            if (line.isBlank()) return EMPTY
            val parts = line.split(SEPARATOR, limit = FIELDS)
            if (parts.size < FIELDS) return EMPTY
            fun int(i: Int) = parts[i].toIntOrNull()?.coerceAtLeast(0) ?: 0
            return GroupRouteCounts(
                bySenderKey = int(0),
                oneByOne = int(1),
                split = int(2),
                keysHandedOut = int(3),
                rotations = int(4),
                lastAt = parts[5].toLongOrNull() ?: 0L,
                lastReason = parts[6]
            )
        }
    }
}

/**
 * Where the send path finds the one [GroupRouteLedger], set by the repository that keeps it.
 * Unset (a test, or nothing built yet) counts nothing. Counting never throws into a send.
 */
internal object GroupRouteCounter {
    @Volatile
    var ledger: GroupRouteLedger? = null

    fun sent(route: GroupRouteLedger.Route, reason: String) {
        runCatching { ledger?.sent(route, reason) }
    }

    fun keysHandedOut(devices: Int) {
        runCatching { ledger?.keysHandedOut(devices) }
    }

    fun rotated() {
        runCatching { ledger?.rotated() }
    }
}
