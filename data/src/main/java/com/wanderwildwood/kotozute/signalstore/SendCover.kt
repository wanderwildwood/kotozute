package com.wanderwildwood.kotozute.signalstore

/**
 * Keeps the app running from the press of Send until nothing is being sent any more.
 *
 * With "Keep Signal connected" off nothing else does: leave the app while a photo is uploading
 * and Android may freeze it part way, and the message then waits for the app to be opened again.
 *
 * It only holds the door open. It never sends, and nothing here can fail a send: [start] and
 * [stop] are for `SignalSendService`, and either going wrong leaves the send as it was before.
 *
 * [stop] comes a moment after the last send, by way of [later], because sends come in rows (words,
 * then a view-once photo; several forwarded messages) and once the app has been left Android
 * will not let the service start again for the next one.
 */
internal class SendCover(
    private val start: () -> Unit,
    private val stop: () -> Unit,
    private val later: (() -> Unit) -> Unit
) {

    private val lock = Any()
    private var running = 0

    fun <T> during(send: () -> T): T {
        begin()
        try {
            return send()
        } finally {
            end()
        }
    }

    // Started on every send and not only the first: that one may have been refused, begun with
    // the app away. Under the lock, so a stop can never land after the start of a newer send.
    private fun begin() = synchronized(lock) {
        running++
        runCatching(start)
        Unit
    }

    private fun end() {
        val idle = synchronized(lock) { --running == 0 }
        if (idle) runCatching { later(::stopIfIdle) }
    }

    private fun stopIfIdle() = synchronized(lock) {
        if (running == 0) runCatching(stop)
        Unit
    }
}
