package com.wanderwildwood.kotozute.signalstore

import android.content.Context
import com.wanderwildwood.kotozute.util.Preferences
import timber.log.Timber

/**
 * The switch that sends every group message the way it went before sender keys: Settings,
 * Signal, Network, "Send group messages one by one". Off by default: sender keys are on.
 *
 * On, a group send is master's exactly -- the group read from the server for every send
 * ([GroupSendState.forSend] with `legacyOnly`), and every member sent to one by one, sealed as
 * before, nobody held back ([GroupSendState.split] with no state). It is the way out of a fault
 * in sender keys that needs no new build, and the intended way back for anybody who wants the
 * old behaviour: a store at v47 cannot be opened by an older release (see the protocol store's
 * upgrade, which only steps forward), so a rollback is a newer build with this on.
 *
 * Kept in the app's default preferences under [Preferences.SIGNAL_GROUPS_ONE_BY_ONE], written
 * by Settings through [Preferences.signalGroupsOneByOne]. Read on every group send, so a change
 * takes effect on the next one.
 */
internal object SenderKeySwitch {

    /** Whether group sends go one by one. A store that will not answer says no. */
    fun legacyOnly(context: Context): Boolean = runCatching {
        @Suppress("DEPRECATION")
        android.preference.PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getBoolean(Preferences.SIGNAL_GROUPS_ONE_BY_ONE, false)
    }.onFailure { Timber.w(it, "signal group send: could not read the one-by-one setting") }
        .getOrDefault(false)
}
