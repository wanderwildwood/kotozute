package com.wanderwildwood.kotozute.signalstore

import org.whispersystems.signalservice.internal.push.Content
import timber.log.Timber

/**
 * Sent transcripts this account's other devices are still owed, and when to try each again.
 *
 * ⚠ The case this exists for: a group message reached its members, and the copy for the
 * account's own other devices -- the sent transcript, which the library sends last -- was
 * refused, typically by a rate limit. The library threw, the throw read as "nothing was sent",
 * and the composer offered to send again: a second copy to every member under a new timestamp,
 * while the main phone and Desktop never heard of the first one.
 *
 * The send is now reported as sent and the transcript kept here, exactly as it would have gone,
 * and sent again later under the message's **original** timestamp. Upstream reaches the same
 * end by retrying the whole job under the same timestamp (`PushGroupSendJob`, whose lifespan is
 * a day) and letting every device drop what it already has; this sends only the part that is
 * missing.
 *
 * Backoff doubles from a minute to an hour, and a server's Retry-After is honoured when it is
 * longer. After [LIFESPAN_MS] a transcript is given up, as upstream's job lifespan gives up.
 */
internal class OwedTranscripts(private val db: ProtocolDatabase) {

    data class Owed(val sentTimestamp: Long, val content: Content, val attempts: Int, val owedSince: Long)

    /** Keeps [content] to be sent to this account's other devices later. */
    fun owe(sentTimestamp: Long, content: Content, now: Long = System.currentTimeMillis(), retryAfterMs: Long? = null) =
        withStoreLock(db) {
            if (sentTimestamp <= 0) return@withStoreLock
            db.writableDatabase.execSQL(
                """
                INSERT OR REPLACE INTO transcript_owed (sent_timestamp, content, owed_since, attempts, next_at)
                VALUES (?, ?, ?, 0, ?)
                """.trimIndent(),
                arrayOf<Any?>(sentTimestamp, content.encode(), now, nextAttemptAt(0, now, retryAfterMs))
            )
        }

    /** What is due now, oldest first. One that will not decode is dropped and said. */
    fun due(now: Long = System.currentTimeMillis()): List<Owed> = withStoreLock(db) {
        val unreadable = mutableListOf<Long>()
        val owed = db.readableDatabase.rawQuery(
            """
            SELECT sent_timestamp, content, attempts, owed_since FROM transcript_owed
            WHERE next_at <= ? ORDER BY sent_timestamp
            """.trimIndent(),
            arrayOf(now.toString())
        ).use { c ->
            val list = mutableListOf<Owed>()
            while (c.moveToNext()) {
                val at = c.getLong(0)
                val content = runCatching { Content.ADAPTER.decode(c.getBlob(1)) }.getOrNull()
                if (content == null) unreadable += at else list += Owed(at, content, c.getInt(2), c.getLong(3))
            }
            list
        }
        if (unreadable.isNotEmpty()) {
            Timber.w("signal transcript: %d owed copy(ies) would not decode; dropped", unreadable.size)
            unreadable.forEach { settled(it) }
        }
        owed
    }

    /** Sent, or never going to be: either way no longer owed. */
    fun settled(sentTimestamp: Long) = withStoreLock(db) {
        db.writableDatabase.compileStatement("DELETE FROM transcript_owed WHERE sent_timestamp = ?").use { s ->
            s.bindLong(1, sentTimestamp)
            s.executeUpdateDelete()
        }
    }

    /** Tried and refused again: counted, and put off. */
    fun failedAgain(owed: Owed, now: Long = System.currentTimeMillis(), retryAfterMs: Long? = null) = withStoreLock(db) {
        val attempts = owed.attempts + 1
        db.writableDatabase.compileStatement(
            "UPDATE transcript_owed SET attempts = ?, next_at = ? WHERE sent_timestamp = ?"
        ).use { s ->
            s.bindLong(1, attempts.toLong())
            s.bindLong(2, nextAttemptAt(attempts, now, retryAfterMs))
            s.bindLong(3, owed.sentTimestamp)
            s.executeUpdateDelete()
        }
    }

    /** Gives up on the ones owed longer than [LIFESPAN_MS], and says how many. */
    fun abandonExpired(now: Long = System.currentTimeMillis()): Int = withStoreLock(db) {
        db.writableDatabase.compileStatement("DELETE FROM transcript_owed WHERE owed_since <= ?").use { s ->
            s.bindLong(1, now - LIFESPAN_MS)
            s.executeUpdateDelete().also { gone ->
                if (gone > 0) Timber.w("signal transcript: gave up on %d copy(ies) for the other devices after a day", gone)
            }
        }
    }

    companion object {
        /** Upstream's `PushGroupSendJob` lifespan: a day. */
        const val LIFESPAN_MS = 24L * 60 * 60 * 1000

        private const val FIRST_WAIT_MS = 60_000L
        private const val LONGEST_WAIT_MS = 60L * 60 * 1000

        /**
         * When to try again after [attempts] refusals: a minute, doubling to an hour, or the
         * server's Retry-After when that is longer. Never sooner than the server asked.
         */
        fun nextAttemptAt(attempts: Int, now: Long, retryAfterMs: Long?): Long {
            val doubled = FIRST_WAIT_MS shl attempts.coerceIn(0, 6)
            val backoff = doubled.coerceAtMost(LONGEST_WAIT_MS)
            val wait = maxOf(backoff, retryAfterMs?.coerceAtLeast(0L) ?: 0L)
            return now + wait
        }

        /**
         * Tries each owed transcript once, under the message's **original** timestamp.
         *
         * A refusal that says to slow down stops the round: the server is saying wait, and the
         * rest would only be refused too. An account with no other device left settles them,
         * since there is nobody to tell.
         *
         * @param send sends one, returning whether it went; may throw.
         * @return how many went.
         */
        fun retry(
            owed: List<Owed>,
            otherDevices: () -> Boolean,
            send: (Content, Long) -> Boolean,
            settled: (Long) -> Unit,
            failedAgain: (Owed, Long?) -> Unit
        ): Int {
            var went = 0
            for (entry in owed) {
                if (!otherDevices()) {
                    settled(entry.sentTimestamp)
                    continue
                }
                val outcome = runCatching { send(entry.content, entry.sentTimestamp) }
                if (outcome.getOrNull() == true) {
                    settled(entry.sentTimestamp)
                    went++
                    continue
                }
                val failure = outcome.exceptionOrNull()
                Timber.w(failure, "signal transcript: still could not send the copy for the other devices")
                failedAgain(entry, failure?.let { SignalSender.retryAfterOf(it) })
                if (failure != null && SignalSender.isRateLimit(failure)) break
            }
            return went
        }

        /**
         * The transcript upstream's library sends after a group send, built from what went to
         * the members: `SignalServiceMessageSender.createMultiDeviceSentTranscriptContent` with
         * no single recipient, field for field -- the members reached as unidentified-delivery
         * statuses (`unidentified = false`, as the library writes it), the message itself, its
         * timer's start when it has one, and a view-once message without its attachments.
         *
         * @param sent the exact content one member was sent, which carries the uploaded
         *   attachment pointers rather than files to upload again.
         * @param reached the members it reached, as binary service ids, and for one known only
         *   by phone-number identity, that identity's key.
         * @return null when there is no message in [sent] to describe.
         */
        fun transcriptOf(
            sent: Content,
            timestamp: Long,
            reached: List<Pair<okio.ByteString, okio.ByteString?>>,
            now: Long,
            padding: okio.ByteString
        ): Content? {
            var message = sent.dataMessage ?: return null
            val timerStarted = if ((message.expireTimer ?: 0) > 0) now else null
            if (message.isViewOnce == true) {
                message = message.copy(attachments = emptyList())
            }
            val transcript = org.whispersystems.signalservice.internal.push.SyncMessage.Sent(
                timestamp = timestamp,
                message = message,
                expirationStartTimestamp = timerStarted,
                unidentifiedStatus = reached.map { (id, pniKey) ->
                    org.whispersystems.signalservice.internal.push.SyncMessage.Sent.UnidentifiedDeliveryStatus(
                        destinationServiceIdBinary = id,
                        unidentified = false,
                        destinationPniIdentityKey = pniKey
                    )
                },
                isRecipientUpdate = false
            )
            return Content(
                syncMessage = org.whispersystems.signalservice.internal.push.SyncMessage(
                    sent = transcript,
                    padding = padding
                )
            )
        }
    }
}
