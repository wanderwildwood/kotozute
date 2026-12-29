package com.wanderwildwood.kotozute.feature.desktopsync

import timber.log.Timber
import java.io.File

/**
 * Optional peer-to-peer transport for Desktop Sync over Iroh (QUIC TLS 1.3 + NAT traversal).
 *
 * When enabled, the native library (`libkotozute_iroh.so`, built from `iroh-sync/android/`)
 * binds an Iroh endpoint using a persistent Ed25519 key in the app's private storage and pipes
 * each incoming QUIC stream (`ALPN: kotozute-sync/1`) directly to `127.0.0.1:<PORT>`, where
 * [DesktopSyncServer] enforces the usual pairing code and per-browser bearer token.
 *
 * Builds without the native library degrade cleanly: [isAvailable] is false and the Settings
 * switch is hidden.
 */
object DesktopSyncIroh {

    private val loaded: Boolean = runCatching {
        System.loadLibrary("kotozute_iroh")
        true
    }.getOrElse { false }

    /** True when `libkotozute_iroh.so` was packaged into this build. */
    val isAvailable: Boolean get() = loaded

    @Volatile
    var endpointId: String? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    @JvmStatic
    private external fun nativeStart(keyDir: String, localPort: Int): String

    @JvmStatic
    private external fun nativeStop()

    @JvmStatic
    private external fun nativeEndpointId(): String

    /**
     * Starts the Iroh listener on a background thread so binding never blocks the service main
     * thread. Calls [onResult] once the endpoint is bound or failed.
     */
    fun startAsync(keyDir: File, localPort: Int, onResult: ((String?, String?) -> Unit)? = null) {
        if (!loaded) {
            lastError = "native library not bundled"
            onResult?.invoke(null, lastError)
            return
        }
        Thread({
            val raw = runCatching { nativeStart(keyDir.absolutePath, localPort) }
                .getOrElse { "ERR:${it.message ?: it.javaClass.simpleName}" }
            if (raw.startsWith("ERR:") || !isValidEndpointId(raw)) {
                val err = raw.removePrefix("ERR:").ifBlank { "could not start Iroh endpoint" }
                endpointId = null
                lastError = err
                Timber.w("Desktop Sync (Iroh): start failed: %s", err)
                onResult?.invoke(null, err)
            } else {
                endpointId = raw
                lastError = null
                Timber.i("Desktop Sync (Iroh): listening as %s -> 127.0.0.1:%d", raw, localPort)
                onResult?.invoke(raw, null)
            }
        }, "kotozute-iroh-start").apply { isDaemon = true }.start()
    }

    fun stop() {
        endpointId = null
        lastError = null
        if (!loaded) return
        runCatching { nativeStop() }.onFailure { Timber.w(it, "Desktop Sync (Iroh): stop failed") }
    }

    /** True for a 32-byte Ed25519 Iroh EndpointId encoded as 64 lowercase hex characters. */
    internal fun isValidEndpointId(id: String?): Boolean {
        if (id == null || id.length != 64) return false
        return id.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /** Label + URI pair shown in Show link when Iroh is active. */
    internal fun linkEntry(id: String): Pair<String, String> = "Iroh" to "iroh://$id"
}
