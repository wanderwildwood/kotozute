package com.wanderwildwood.kotozute.feature.moving

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.feature.main.DuraSpeed
import com.wanderwildwood.kotozute.common.base.QkThemedActivity
import com.wanderwildwood.kotozute.common.util.einkDialog
import com.wanderwildwood.kotozute.common.util.extensions.hideKeyboard
import com.wanderwildwood.kotozute.common.util.extensions.showKeyboard
import com.wanderwildwood.kotozute.common.widget.PreferenceView
import com.wanderwildwood.kotozute.common.widget.QkEditText
import com.wanderwildwood.kotozute.moving.SpeedCheck
import dagger.android.AndroidInjection

/**
 * Settings, Sending, Reply while moving. Location is asked for here and nowhere else, and only
 * once the switch is turned on.
 */
class MovingReplyActivity : QkThemedActivity() {

    private lateinit var on: PreferenceView
    private lateinit var texts: PreferenceView
    private lateinit var signal: PreferenceView
    private lateinit var words: PreferenceView
    private lateinit var location: PreferenceView
    private lateinit var switches: View
    private lateinit var editor: View
    private lateinit var field: QkEditText

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        render()
        if (!SpeedCheck.hasLocation(this)) openAppSettings() else if (!SpeedCheck.hasBackground(this)) explainBackground()
    }

    private val askBackground = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        render()
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            openAppSettings()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.moving_reply_activity)
        showBackButton(true)
        on = findViewById(R.id.movingOn)
        texts = findViewById(R.id.movingTexts)
        signal = findViewById(R.id.movingSignal)
        words = findViewById(R.id.movingWords)
        location = findViewById(R.id.movingLocation)
        switches = findViewById(R.id.movingSwitches)
        editor = findViewById(R.id.movingEditor)
        field = findViewById(R.id.movingField)

        on.setOnClickListener {
            prefs.movingReply.set(!prefs.movingReply.get())
            render()
            if (prefs.movingReply.get() && !SpeedCheck.hasBackground(this)) fixLocation()
        }
        texts.setOnClickListener { prefs.movingReplyTexts.set(!prefs.movingReplyTexts.get()); render() }
        signal.setOnClickListener { prefs.movingReplySignal.set(!prefs.movingReplySignal.get()); render() }
        words.setOnClickListener { edit(true) }
        location.setOnClickListener { fixLocation() }
        findViewById<Button>(R.id.movingReset).setOnClickListener {
            field.setText(firstWording())
            field.setSelection(field.text?.length ?: 0)
        }
        findViewById<Button>(R.id.movingSave).setOnClickListener {
            val typed = field.text.toString().trim()
            // The first wording is kept as blank, so a later one reaches whoever never wrote their own.
            prefs.movingReplyText.set(if (typed == firstWording()) "" else typed)
            edit(false)
        }
        edit(savedInstanceState?.getBoolean(EDITING) == true)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(EDITING, editor.visibility == View.VISIBLE)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (editor.visibility == View.VISIBLE) edit(false) else super.onBackPressed()
    }

    private fun firstWording() = getString(com.wanderwildwood.kotozute.data.R.string.moving_reply_default)

    private fun edit(editing: Boolean) {
        val wasEditing = editor.visibility == View.VISIBLE
        switches.visibility = if (editing) View.GONE else View.VISIBLE
        editor.visibility = if (editing) View.VISIBLE else View.GONE
        setTitle(if (editing) R.string.moving_reply_text_title else R.string.moving_reply_title)
        if (editing) {
            field.setText(prefs.movingReplyText.get().ifBlank { firstWording() })
            field.setSelection(field.text?.length ?: 0)
            field.showKeyboard()
        } else {
            if (wasEditing) field.hideKeyboard()
            render()
        }
    }

    private fun render() {
        val isOn = prefs.movingReply.get()
        on.checkbox.isChecked = isOn
        texts.checkbox.isChecked = prefs.movingReplyTexts.get()
        signal.checkbox.isChecked = prefs.movingReplySignal.get()
        words.summary = prefs.movingReplyText.get().ifBlank { firstWording() }
        location.summary = when {
            !SpeedCheck.hasLocation(this) -> getString(R.string.moving_reply_location_none)
            !SpeedCheck.hasBackground(this) -> getString(R.string.moving_reply_location_while, alwaysLabel())
            !SpeedCheck.isGpsOn(this) -> getString(R.string.moving_reply_location_off)
            else -> getString(R.string.moving_reply_location_ok)
        }
        fun show(view: View, shown: Boolean) { view.visibility = if (shown) View.VISIBLE else View.GONE }
        listOf(texts, words, location).forEach { show(it, isOn) }
        show(signal, isOn && prefs.signalEnabled.get())
        findViewById<TextView>(R.id.movingNote).text = listOfNotNull(
            getString(R.string.moving_reply_note),
            getString(R.string.moving_reply_note_signal).takeIf { prefs.signalEnabled.get() }
        ).joinToString("\n\n")
    }

    /** What this phone's own screen calls the choice. MuditaOS shows "Share", and tells apps otherwise. */
    private fun alwaysLabel(): String = getString(
        if (DuraSpeed.isMuditaOs(this)) R.string.moving_reply_location_always_mudita
        else R.string.moving_reply_location_always
    )

    private fun fixLocation() = when {
        !SpeedCheck.hasLocation(this) -> askLocation.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
        !SpeedCheck.hasBackground(this) -> explainBackground()
        !SpeedCheck.isGpsOn(this) -> open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        else -> openAppSettings()
    }

    private fun explainBackground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        einkDialog()
            .setTitle(R.string.moving_reply_location)
            .setMessage(getString(R.string.moving_reply_location_why, alwaysLabel()))
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.button_continue) { _, _ ->
                askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            .show()
    }

    private fun openAppSettings() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }
    }

    companion object {
        private const val EDITING = "editing"
        fun intent(context: Context) = Intent(context, MovingReplyActivity::class.java)
    }
}
