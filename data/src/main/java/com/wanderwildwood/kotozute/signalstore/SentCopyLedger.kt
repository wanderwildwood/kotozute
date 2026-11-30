package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.SentCopyCounts

/**
 * What became of the copies of this account's own sends that its other devices hand this phone.
 *
 * A message sent from the main phone or from Desktop reaches a linked device as a sent
 * transcript (`SyncMessage.Sent`). Between the socket and a row in a conversation there are a
 * dozen places it can end -- the validator, the normalizer's exits, the store refusing to move a
 * row -- each one right on its own terms and each one silent in a release build, which logs
 * nothing. So a copy that never appears looked exactly like a copy that never came. This keeps
 * the count of each ending and the last reason, so the Connection line can say which.
 *
 * ⚠ Counts and machine reasons only. Nothing a message said, nobody it went to, no number and
 * no name: this is written to the preferences and shown on screen.
 *
 * Persisted through [load] and [keep] as one short line, so it survives a restart -- the
 * question it answers is usually asked a day after the copy went missing.
 */
class SentCopyLedger(
    private val load: () -> String,
    private val keep: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis
) {

    /** How one copy ended. [SEEN] is counted first, then exactly one of the others. */
    enum class Outcome {
        /** It arrived and opened. */
        SEEN,

        /** Handed to the conversation list. */
        FILED,

        /** Ended on purpose: it was not a message (a recipient update, a timer change...). */
        NOT_A_MESSAGE,

        /** It threw while being processed, and is kept to be processed again. */
        HELD,

        /** Ended without a row, and not on purpose. */
        REFUSED,

        /**
         * Counted as filed, then the store would not keep it after all (a row with that id is
         * already in another conversation). Moves one from filed to refused.
         */
        UNFILED
    }

    @Synchronized
    fun record(outcome: Outcome, reason: String = "") {
        val c = counts()
        val why = clean(reason)
        val next = when (outcome) {
            Outcome.SEEN -> c.copy(seen = c.seen + 1)
            Outcome.FILED -> c.copy(filed = c.filed + 1)
            Outcome.NOT_A_MESSAGE -> c.copy(notMessages = c.notMessages + 1)
            Outcome.HELD -> c.copy(held = c.held + 1, lastReason = why, lastAt = now())
            Outcome.REFUSED -> c.copy(refused = c.refused + 1, lastReason = why, lastAt = now())
            Outcome.UNFILED -> c.copy(
                filed = (c.filed - 1).coerceAtLeast(0),
                refused = c.refused + 1,
                lastReason = why,
                lastAt = now()
            )
        }
        runCatching { keep(encode(next)) }
    }

    @Synchronized
    fun counts(): SentCopyCounts = decode(runCatching { load() }.getOrDefault(""))

    /** Starts again from nothing; for a phone unlinked and linked afresh. */
    @Synchronized
    fun clear() {
        runCatching { keep("") }
    }

    companion object {
        private const val SEPARATOR = '|'

        /** Longest reason kept. A machine reason is a word or two; anything longer is noise. */
        private const val REASON_MAX = 80

        val EMPTY = SentCopyCounts(0, 0, 0, 0, 0, "", 0L)

        /**
         * A reason as it may be stored and shown: one line, no separator, short. Digits are
         * dropped as well, so a library message that happens to carry a timestamp or a number
         * cannot put one on the screen.
         */
        internal fun clean(reason: String): String =
            reason.map { ch ->
                when {
                    ch == SEPARATOR || ch.isISOControl() -> ' '
                    ch.isDigit() -> '#'
                    else -> ch
                }
            }.joinToString("").trim().take(REASON_MAX)

        internal fun encode(c: SentCopyCounts): String = listOf(
            c.seen, c.filed, c.notMessages, c.held, c.refused, c.lastAt, c.lastReason
        ).joinToString(SEPARATOR.toString())

        /** Whatever is unreadable reads as nothing yet, never as a failure. */
        internal fun decode(line: String): SentCopyCounts {
            if (line.isBlank()) return EMPTY
            val parts = line.split(SEPARATOR, limit = 7)
            if (parts.size < 7) return EMPTY
            fun int(i: Int) = parts[i].toIntOrNull()?.coerceAtLeast(0) ?: 0
            return SentCopyCounts(
                seen = int(0),
                filed = int(1),
                notMessages = int(2),
                held = int(3),
                refused = int(4),
                lastAt = parts[5].toLongOrNull() ?: 0L,
                lastReason = parts[6]
            )
        }
    }
}
