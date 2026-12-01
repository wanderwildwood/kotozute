package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.SelfReset
import com.wanderwildwood.kotozute.repository.SignalRepository.UnreadCounts

/**
 * Messages that would not decrypt, split by who sent them, and what this phone did about each.
 *
 * "128 message(s) could not be read" says nothing about the one question that decides the
 * answer: were they from the account's **own** other devices -- sent copies, read syncs, the
 * main phone talking to this one -- or from other people? Upstream answers the two differently
 * (`MessageDecryptor.buildResultForDecryptionError`): other people get a retry receipt, our own
 * devices get no receipt and a session reset instead (`AutomaticSessionResetJob`). This keeps,
 * for messages that failed on their first try only, how many of each, the last own device and
 * the exception's class, whether a receipt went, and how the last reset ended and when.
 *
 * ⚠ Counts, a device number, a class name and times only. Nothing a message said, nobody's id,
 * no number and no name: this is written to the preferences and shown on screen.
 *
 * Persisted through [load] and [keep] as one short line, as [SentCopyLedger] is.
 */
class UnreadLedger(
    private val load: () -> String,
    private val keep: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis
) {

    /**
     * A message failed to decrypt on its first try.
     *
     * @param ownDevice the device id when it came from one of our own devices, else null.
     * @param reason the exception's class, nothing more.
     * @param retryReceiptSent whether the sender was asked to send it again.
     */
    @Synchronized
    fun failed(ownDevice: Int?, reason: String, retryReceiptSent: Boolean) {
        val c = state()
        val why = SentCopyLedger.clean(reason)
        val next = if (ownDevice != null) {
            c.copy(ownNew = c.ownNew + 1, lastOwnDevice = ownDevice, lastOwnReason = why, lastOwnAt = now())
        } else {
            c.copy(
                othersNew = c.othersNew + 1,
                receiptsSent = c.receiptsSent + if (retryReceiptSent) 1 else 0,
                receiptsNotSent = c.receiptsNotSent + if (retryReceiptSent) 0 else 1,
                lastOtherReason = why,
                lastOtherAt = now()
            )
        }
        runCatching { keep(encode(next)) }
    }

    /** How a reset of the session with one of our own devices ended. */
    @Synchronized
    fun reset(outcome: SelfReset) {
        if (outcome == SelfReset.NONE) return
        runCatching { keep(encode(state().copy(reset = outcome, resetAt = now()))) }
    }

    /** What is kept, with the kept-envelope split left at zero for the caller to fill in. */
    @Synchronized
    fun counts(): UnreadCounts = state()

    /** Starts again from nothing; for a phone unlinked and linked afresh. */
    @Synchronized
    fun clear() {
        runCatching { keep("") }
    }

    private fun state(): UnreadCounts = decode(runCatching { load() }.getOrDefault(""))

    companion object {
        private const val SEPARATOR = '|'
        private const val FIELDS = 11

        val EMPTY = UnreadCounts()

        internal fun encode(c: UnreadCounts): String = listOf(
            c.ownNew, c.othersNew, c.lastOwnDevice, c.lastOwnAt, c.reset.name, c.resetAt,
            c.receiptsSent, c.receiptsNotSent, c.lastOtherAt, c.lastOwnReason, c.lastOtherReason
        ).joinToString(SEPARATOR.toString())

        /** Whatever is unreadable reads as nothing yet, never as a failure. */
        internal fun decode(line: String): UnreadCounts {
            if (line.isBlank()) return EMPTY
            val parts = line.split(SEPARATOR, limit = FIELDS)
            if (parts.size < FIELDS) return EMPTY
            fun int(i: Int) = parts[i].toIntOrNull()?.coerceAtLeast(0) ?: 0
            fun long(i: Int) = parts[i].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            return UnreadCounts(
                ownNew = int(0),
                othersNew = int(1),
                lastOwnDevice = int(2),
                lastOwnAt = long(3),
                reset = SelfReset.entries.firstOrNull { it.name == parts[4] } ?: SelfReset.NONE,
                resetAt = long(5),
                receiptsSent = int(6),
                receiptsNotSent = int(7),
                lastOtherAt = long(8),
                lastOwnReason = parts[9],
                lastOtherReason = parts[10]
            )
        }

        /**
         * Whether a kept envelope that would not decrypt came from one of our own devices.
         *
         * A row whose own-device reset was queued is marked asked with **no sender** and the
         * device in `retry_device` (see `SignalReceiver.lastSelfRepairDevice`); one from before
         * that is told by its envelope's source, or by an asked sender that is ourselves.
         * Pure, for the tests.
         */
        internal fun keptIsOwn(
            retryRequested: Boolean,
            retrySender: String?,
            retryDevice: Int,
            envelopeSender: String?,
            selfAci: String?
        ): Boolean {
            if (selfAci.isNullOrBlank()) return false
            if (retryRequested && retrySender == null && retryDevice > 0) return true
            return envelopeSender == selfAci || retrySender == selfAci
        }
    }
}
