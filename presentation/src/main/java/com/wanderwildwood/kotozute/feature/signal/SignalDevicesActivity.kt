package com.wanderwildwood.kotozute.feature.signal

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.integration.android.IntentIntegrator
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.base.QkThemedActivity
import com.wanderwildwood.kotozute.common.util.einkDialog
import com.wanderwildwood.kotozute.repository.AddDeviceResult
import com.wanderwildwood.kotozute.repository.SignalDevice
import com.wanderwildwood.kotozute.repository.SignalRepository
import dagger.android.AndroidInjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The other devices on this Signal account, for a phone that is the account's primary:
 * add one by scanning the QR code Signal Desktop shows, or unlink one.
 *
 * Upstream's Linked devices screen, kept small. Only a primary may add or remove devices, so
 * a phone that is itself linked never reaches this: the Settings row is hidden for it, and
 * the repository refuses again underneath.
 */
class SignalDevicesActivity : QkThemedActivity() {

    @Inject lateinit var signalRepo: SignalRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var add: Button
    private var busy: Job? = null
    // A scanned code waiting on the confirmation. Kept across a rebuild of the screen (a turn,
    // a change of theme), so the question comes back instead of vanishing with the old screen.
    private var pendingCode: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        // The layout carries the shared top bar, which the base class needs: built without
        // one, this screen closed the moment it opened.
        setContentView(R.layout.signal_devices_activity)
        title = getString(R.string.signal_devices_title)
        showBackButton(true)

        val column = findViewById<LinearLayout>(R.id.column)
        TextView(this).apply {
            setText(R.string.signal_devices_intro)
            column.addView(this)
        }
        add = houseButton().apply {
            setText(R.string.signal_devices_add)
            setOnClickListener { scan() }
            column.addView(this)
        }
        status = TextView(this).apply { column.addView(this) }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            column.addView(this)
        }
        savedInstanceState?.getString(KEY_PENDING_CODE)?.let { confirmLink(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingCode?.let { outState.putString(KEY_PENDING_CODE, it) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun scan() {
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt(getString(R.string.signal_devices_scan_prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
            .initiateScan()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val scanned = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scanned == null) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        // A cancelled scan says nothing; there is nothing to report.
        val text = scanned.contents ?: return
        // Plainly not a link code: said at once, with nothing to confirm. The full check of
        // the code's contents is still the linker's.
        val uri = runCatching { android.net.Uri.parse(text.trim()) }.getOrNull()
        if (uri == null || uri.scheme != "sgnl" || uri.host != "linkdevice") {
            status.setText(R.string.signal_devices_bad_code)
            return
        }
        confirmLink(text)
    }

    /**
     * Asked before anything is sent. Linking hands the new device this account's keys, so it
     * reads every new message and can send as the account; a code that came from somebody
     * else (a "join this group" or "verify" code that is really a link code) would give all of
     * that to them. Signal asks the same after every scan.
     */
    private fun confirmLink(text: String) {
        pendingCode = text
        einkDialog()
            .setTitle(R.string.signal_devices_link_title)
            .setMessage(R.string.signal_devices_link_body)
            .setNegativeButton(android.R.string.cancel) { _, _ -> pendingCode = null }
            .setOnCancelListener { pendingCode = null }
            .setPositiveButton(R.string.signal_devices_link) { _, _ ->
                pendingCode = null
                link(text)
            }
            .show()
    }

    private fun link(text: String) {
        add.isEnabled = false
        status.setText(R.string.signal_devices_adding)
        busy = scope.launch {
            val result = signalRepo.addLinkedDevice(text)
            add.isEnabled = true
            status.text = getString(
                when (result) {
                    AddDeviceResult.Linked -> R.string.signal_devices_added
                    AddDeviceResult.BadCode -> R.string.signal_devices_bad_code
                    AddDeviceResult.LimitReached -> R.string.signal_devices_limit
                    AddDeviceResult.NotPrimary -> R.string.signal_devices_not_primary
                    AddDeviceResult.Failed -> R.string.signal_devices_failed
                }
            )
            refresh()
        }
    }

    private fun refresh() {
        scope.launch {
            val devices = signalRepo.linkedDevices()
            list.removeAllViews()
            if (devices == null) {
                list.addView(TextView(this@SignalDevicesActivity).apply { setText(R.string.signal_devices_unread) })
                return@launch
            }
            if (devices.isEmpty()) {
                list.addView(TextView(this@SignalDevicesActivity).apply { setText(R.string.signal_devices_none) })
                return@launch
            }
            devices.forEach { d -> list.addView(row(d)) }
        }
    }

    /** The outlined button of the other screens. One made in code has to be given it by hand. */
    private fun houseButton() = Button(this, null, 0, R.style.EInkButton).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (12 * resources.displayMetrics.density).toInt() }
    }

    private fun row(d: SignalDevice): View {
        val name = d.name.ifBlank { getString(R.string.signal_account_device_unnamed) }
        val seen = lastSeenDay(this, d.lastSeen)
        return houseButton().apply {
            text = getString(R.string.signal_devices_row, name, seen)
            setOnClickListener { confirmRemove(d, name) }
        }
    }

    private fun confirmRemove(d: SignalDevice, name: String) {
        einkDialog()
            .setTitle(getString(R.string.signal_devices_remove_title, name))
            .setMessage(R.string.signal_devices_remove_body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.signal_devices_remove) { _, _ ->
                scope.launch {
                    status.setText(
                        if (signalRepo.removeLinkedDevice(d.id)) R.string.signal_devices_removed
                        else R.string.signal_devices_remove_failed
                    )
                    refresh()
                }
            }
            .show()
    }

    companion object {
        private const val KEY_PENDING_CODE = "pending_link_code"

        fun intent(context: Context) = Intent(context, SignalDevicesActivity::class.java)
    }
}
