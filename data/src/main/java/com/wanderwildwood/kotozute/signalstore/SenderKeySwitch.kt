package com.wanderwildwood.kotozute.signalstore

import android.content.Context
import timber.log.Timber

/**
 * The internal switch that sends every group message the old way, one by one, instead of by
 * sender key. Off by default: sender keys are on.
 *
 * Not a setting. It is here so the two ways can be compared on a test group, and so a fault in
 * the new way has a way out that needs no new build. It changes only how a group message
 * travels; the group is still read from what is kept locally either way.
 *
 * Kept in its own preferences file, `signal-sender-keys.xml`, as the boolean
 * `legacy_group_sends`. Read on every group send, so a change takes effect on the next one.
 */
internal object SenderKeySwitch {

    const val PREFS = "signal-sender-keys"
    const val LEGACY_GROUP_SENDS = "legacy_group_sends"

    /** Whether group sends are forced the old way. A store that will not answer says no. */
    fun legacyOnly(context: Context): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(LEGACY_GROUP_SENDS, false)
    }.onFailure { Timber.w(it, "signal group send: could not read the sender key switch") }
        .getOrDefault(false)

    fun set(context: Context, legacyOnly: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(LEGACY_GROUP_SENDS, legacyOnly)
            .apply()
    }
}
