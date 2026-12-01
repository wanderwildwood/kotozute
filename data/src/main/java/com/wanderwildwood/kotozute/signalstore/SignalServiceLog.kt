package com.wanderwildwood.kotozute.signalstore

import org.signal.core.util.logging.Log
import timber.log.Timber

/**
 * Points the Signal service layer's logging at Timber.
 *
 * That layer logs through its own `Log`, which starts as a no-op. Everything it has to say
 * while linking or receiving -- "Macs do not match", "Version does not match expected",
 * "Device address is null" -- is discarded until something is registered here, and a failure
 * then reports only that it failed. This is the difference between debugging and guessing.
 *
 * Registered once; calling twice would double every line.
 *
 * The same one logger also hands [SendTimings] the few lines that say where a send's time goes
 * (a retry on a 409 or 410, a pre-key fetch, the start of the transcript to this account's own
 * devices). For that it is installed in every build by [forTimings] -- which forwards nothing
 * to Timber, so a release build logs exactly what it did before -- and [route] additionally
 * turns the forwarding on, as it always has, in debug builds.
 */
object SignalServiceLog {

    @Volatile private var routed = false
    @Volatile private var installed = false

    @Synchronized
    fun route() {
        if (routed) return
        routed = true
        install()
    }

    /** Installs the logger without forwarding anything to Timber. Cheap after the first call. */
    fun forTimings() {
        if (installed) return
        synchronized(this) { install() }
    }

    private fun install() {
        if (installed) return
        installed = true
        Log.initialize(Router)
    }

    private object Router : Log.Logger() {
        // The boolean each of these carries is Signal's "keepLonger" hint for its own ring
        // buffer. There is no ring buffer here -- Timber's own trees decide what is kept --
        // so it is deliberately ignored rather than half-honoured.
        override fun v(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
            if (routed) Timber.tag(tag).v(t, message.orEmpty())
        }

        override fun d(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
            SendTimings.libraryLine(message)
            if (routed) Timber.tag(tag).d(t, message.orEmpty())
        }

        override fun i(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
            SendTimings.libraryLine(message)
            if (routed) Timber.tag(tag).i(t, message.orEmpty())
        }

        override fun w(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
            SendTimings.libraryLine(message)
            if (routed) Timber.tag(tag).w(t, message.orEmpty())
        }

        override fun e(tag: String, message: String?, t: Throwable?, keepLonger: Boolean) {
            if (routed) Timber.tag(tag).e(t, message.orEmpty())
        }

        override fun flush() = Unit
    }
}
