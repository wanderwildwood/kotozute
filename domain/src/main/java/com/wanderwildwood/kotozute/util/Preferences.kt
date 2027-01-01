/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.util

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.f2prateek.rx.preferences2.Preference
import com.f2prateek.rx.preferences2.RxSharedPreferences
import com.wanderwildwood.kotozute.common.util.extensions.versionCode
import io.reactivex.Observable
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class Preferences @Inject constructor(
    context: Context,
    private val rxPrefs: RxSharedPreferences,
    private val sharedPrefs: SharedPreferences
) {

    companion object {
        const val NOTIFY_ONLY_CHOSEN = "notifyOnlyChosen"
        const val NOTIFY_CHOSEN = "notifyChosen"

        /** See [signalProxyEnabled]. Keys shared with the startup read, which has no Preferences yet. */
        const val SIGNAL_PROXY_ENABLED = "signalProxyEnabled"
        const val SIGNAL_PROXY_HOST = "signalProxyHost"
        const val SIGNAL_PROXY_PORT = "signalProxyPort"
        /** Orbot's SOCKS port, which is what nearly everybody turning this on means. */
        const val SIGNAL_PROXY_DEFAULT_HOST = "127.0.0.1"
        const val SIGNAL_PROXY_DEFAULT_PORT = 9050
        /** See [signalGroupsOneByOne]. Read by the data layer on every group send. */
        const val SIGNAL_GROUPS_ONE_BY_ONE = "signalGroupsOneByOne"

        const val NIGHT_MODE_SYSTEM = 0
        const val NIGHT_MODE_OFF = 1
        const val NIGHT_MODE_ON = 2
        const val NIGHT_MODE_AUTO = 3

        const val TEXT_SIZE_SMALL = 0
        const val TEXT_SIZE_NORMAL = 1
        const val TEXT_SIZE_LARGE = 2
        const val TEXT_SIZE_LARGER = 3
        const val TEXT_SIZE_SUPER = 4

        const val NOTIFICATION_PREVIEWS_ALL = 0
        const val NOTIFICATION_PREVIEWS_NAME = 1
        const val NOTIFICATION_PREVIEWS_NONE = 2

        const val NOTIFICATION_ACTION_NONE = 0
        const val NOTIFICATION_ACTION_ARCHIVE = 1
        const val NOTIFICATION_ACTION_DELETE = 2
        const val NOTIFICATION_ACTION_BLOCK = 3
        const val NOTIFICATION_ACTION_CALL = 4
        const val NOTIFICATION_ACTION_READ = 5
        const val NOTIFICATION_ACTION_REPLY = 6
        const val NOTIFICATION_ACTION_SPEAK = 7

        const val SEND_DELAY_NONE = 0
        const val SEND_DELAY_SHORT = 1
        const val SEND_DELAY_MEDIUM = 2
        const val SEND_DELAY_LONG = 3

        const val SWIPE_ACTION_NONE = 0
        const val SWIPE_ACTION_ARCHIVE = 1
        const val SWIPE_ACTION_DELETE = 2
        const val SWIPE_ACTION_BLOCK = 3
        const val SWIPE_ACTION_CALL = 4
        const val SWIPE_ACTION_READ = 5
        const val SWIPE_ACTION_UNREAD = 6
        const val SWIPE_ACTION_SPEAK = 7

        const val BLOCKING_MANAGER_QKSMS = 0
        const val BLOCKING_MANAGER_CC = 1
        const val BLOCKING_MANAGER_SIA = 2
        const val BLOCKING_MANAGER_CB = 3

        const val MESSAGE_LINK_HANDLING_BLOCK = 0
        const val MESSAGE_LINK_HANDLING_ALLOW = 1
        const val MESSAGE_LINK_HANDLING_ASK = 2

        const val CONVERSATION_FILTER_ALL = 0
        const val CONVERSATION_FILTER_GROUPS = 1
        const val CONVERSATION_FILTER_UNKNOWN = 2
    }

    // Internal
    val didSetReferrer = rxPrefs.getBoolean("didSetReferrer", false)
    val night = rxPrefs.getBoolean("night", false)
    val canUseSubId = rxPrefs.getBoolean("canUseSubId", true)
    val version = rxPrefs.getInteger("version", context.versionCode)
    val changelogVersion = rxPrefs.getInteger("changelogVersion", context.versionCode)
    val hasAskedForNotificationPermission = rxPrefs.getBoolean("hasAskedForNotificationPermission", false)
    /**
     * Whether the SMS list asks, along its bottom, to be the texting app while another app is.
     * Off for somebody who uses this one for Signal and leaves texts to the phone's own app:
     * the banner's Hide sets it, and Settings sets it back.
     */
    val askDefaultSms = rxPrefs.getBoolean("askDefaultSms", true)
    val backupDirectory = rxPrefs.getObject("backupDirectory", Uri.EMPTY, UriPreferenceConverter())
    /** Automatic backups: 0 off, 1 daily, 2 weekly. */
    val backupFrequency = rxPrefs.getInteger("backupFrequency", 0)
    /** How many backups an automatic one leaves in the folder. */
    val backupKeep = rxPrefs.getInteger("backupKeep", 3)
    @Deprecated("This should only be accessed when migrating to @blockingManager")
    val sia = rxPrefs.getBoolean("sia", false)

    // User configurable
    val sendAsGroup = rxPrefs.getBoolean("sendAsGroup", true)
    val nightMode = rxPrefs.getInteger("nightMode", when (Build.VERSION.SDK_INT >= 29) {
        true -> NIGHT_MODE_SYSTEM
        false -> NIGHT_MODE_OFF
    })
    val nightStart = rxPrefs.getString("nightStart", "18:00")
    val nightEnd = rxPrefs.getString("nightEnd", "6:00")
    val black = rxPrefs.getBoolean("black", true)
    val autoColor = rxPrefs.getBoolean("autoColor", true)
    val desktopSyncEnabled = rxPrefs.getBoolean("desktopSyncEnabled", false)
    /** Why Desktop Sync last failed to start (and so went off), or empty. Cleared by a start. */
    val desktopSyncFailure = rxPrefs.getString("desktopSyncFailure", "")
    /** The one token every browser shared before 1.36; read once, carried over and erased. */
    val desktopSyncToken = rxPrefs.getString("desktopSyncToken", "")
    /** The paired browsers, one line each: id, SHA-256 of its token, made, last used, label. */
    val desktopSyncBrowsers = rxPrefs.getString("desktopSyncBrowsers", "")
    // Was "Tailscale only"; the key keeps its old name so nobody's setting resets.
    val desktopSyncVpnOnly = rxPrefs.getBoolean("desktopSyncTailscaleOnly", true)

    // Signal. Off unless this phone is actually on the account: the toggle is the result of
    // a working setup, not a switch that can be flipped into a broken state.
    val signalEnabled = rxPrefs.getBoolean("signalEnabled", false)

    /**
     * Whether to talk to Signal's **staging** servers instead of the real ones.
     *
     * ⛔ **A debug affordance.** Staging is a separate world with its own accounts: an account
     * registered there cannot exchange a message with a single real person, while looking
     * entirely registered from the inside. `SignalNetworkConfig` refuses to honour this in a
     * release build, so the flag can be set and simply will not take effect there.
     *
     * ⚠ It has to persist, which is why it is a preference rather than a field set on the
     * register screen. The environment decides which servers *everything* uses, so a phone
     * that registered against staging and came back up pointing at production would hold
     * staging credentials against real hosts -- which fails as authentication errors rather
     * than as anything that names the cause.
     */
    val signalStaging = rxPrefs.getBoolean("signalStaging", false)

    /** When Signal was last reachable, for the honest "last synced" line. */
    val signalLastSync = rxPrefs.getLong("signalLastSync", 0L)

    /**
     * When this phone last asked the primary to send its contacts.
     *
     * ⚠ **The ask is not free, and it is not free on this phone.** A linked device's contacts
     * request makes the primary run a full contacts sync *immediately*, bypassing the cooldown
     * it applies to its own: `SyncMessageProcessor` answers `Request.Type.CONTACTS` with
     * `MultiDeviceContactUpdateJob(true)` -- the `true` is `forceSync`, and without it that job
     * refuses to run twice inside `FULL_SYNC_TIME`, six hours. So asking on every process start
     * means building and uploading the whole contact list from somebody's other phone every
     * time Android restarts this one, which on a phone built to sleep is often.
     */
    val signalLastContactRequest = rxPrefs.getLong("signalLastContactRequest", 0L)

    /**
     * When the account's stored records were last read while nothing of this app was on
     * screen. Upstream's `StorageServiceValues.lastBackgroundSyncTime`; see
     * `BackgroundStorageSync` in the data module.
     */
    val signalStorageLastBackgroundSync = rxPrefs.getLong("signalStorageLastBackgroundSync", 0L)

    /**
     * A background read was put off, so the next time the app comes on screen reads the
     * account's records. Upstream's `StorageServiceValues.needsSyncOnForeground`.
     */
    val signalStorageSyncOnForeground = rxPrefs.getBoolean("signalStorageSyncOnForeground", false)

    /**
     * When the repeated-use Signal keys were last replaced because something would not decrypt.
     *
     * Signal keeps the same value (`lastForcedPreKeyRefresh`) for the same reason: a forced
     * rotation is only allowed once an hour when the keys turn out to be fine, so a run of
     * undecryptable envelopes cannot become a run of rotations.
     */
    val signalLastForcedKeyRotation = rxPrefs.getLong("signalLastForcedKeyRotation", 0L)

    /**
     * When key transparency should next verify this account's own identifiers.
     *
     * Signal's `SignalStore.misc.nextKeyTransparencyTime`, on the same cadence: **seven days**
     * plus a random 0-8 hours, so a household's devices do not all ask at the same instant.
     *
     * ⚠ Written *before* the check runs, exactly as `CheckKeyTransparencyJob.doRun` does. A
     * check that set its next time only on success would retry on every pass after a crash,
     * which turns a failed verification into a hot loop against the server.
     */
    val signalNextKeyTransparencyCheck = rxPrefs.getLong("signalNextKeyTransparencyCheck", 0L)

    /**
     * A key transparency check has failed, and whether the person has been told.
     *
     * Two values rather than one because Signal treats the first failure as probably-stale
     * local data rather than a lying server: it refreshes what the account says, re-sends what
     * this device says, and checks again a day later. Only a **second** failure is worth
     * putting in front of somebody (`CheckKeyTransparencyJob.doRun`).
     */
    val signalKeyTransparencyFailed = rxPrefs.getBoolean("signalKeyTransparencyFailed", false)
    val signalKeyTransparencyFailureSeen = rxPrefs.getBoolean("signalKeyTransparencyFailureSeen", false)

    /**
     * The phone-number identity is still using keys another device made for it.
     *
     * Set when a number change arrives, because the keys it carries were generated by the
     * primary and sent through a sync -- Signal's own comment is *"Rotate the primary-generated
     * keys as soon as possible so we don't rely on them long-term."* Cleared only once a
     * rotation has actually happened.
     *
     * A stored flag rather than a thing attempted once, because attempting it once is what this
     * was: a rotation that did not go was reported as done and nothing came back for it. The
     * periodic pass cannot notice on its own -- its clock is the stored key's age, and the key
     * the primary just sent is brand new. Upstream keeps the same flag
     * (`forcePniSignedPreKeyRotation`, set in `SyncMessageProcessor` and cleared in
     * `PreKeysSyncJob`) for the same reason.
     */
    val signalPniRotationOwed = rxPrefs.getBoolean("signalPniRotationOwed", false)

    /** Whether the one-time battery-optimisation ask has been made; see `BackgroundRunning`. */
    val signalAskedBackground = rxPrefs.getBoolean("signalAskedBackground", false)

    /**
     * The storage record ids whose muted and archived this phone has already applied.
     *
     * Signal applies a storage record only when its id is new to it
     * (`StorageSyncJob` reads just `idDifference.remoteOnlyIds`), and an id changes whenever
     * the record's content does. Re-applying every record on every read instead is what made
     * an unarchive on the phone come undone at the next launch: the account still said
     * archived, unchanged, and it was said again. Lost or empty, every record is applied once,
     * which is how it behaved before this existed.
     */
    val signalAppliedStateRecords = rxPrefs.getStringSet("signalAppliedStateRecords", emptySet())

    /**
     * Whether this device still owes the server its first full set of pre keys.
     *
     * The registration and linking requests carry only a **signed** key and a **last-resort**
     * Kyber key. The one-time keys go up separately, once, right afterwards -- and if that one
     * attempt fails there is nothing behind it. The device keeps working, so nothing looks
     * wrong; every new session opened with it simply falls back to the last-resort key and
     * loses the forward secrecy the one-time keys exist to provide.
     *
     * ⚠ **The periodic pass cannot notice**, for exactly the reason [signalPniRotationOwed]
     * cannot: `PreKeyUploader.maintain` is gated on the *age* of the stored signed key, and on
     * a device that has just registered that key is minutes old. So maintenance answers
     * "not due" and uploads nothing for the length of the refresh interval -- days -- while
     * the account has no one-time keys published at all.
     *
     * ⚠ Set **before** the attempt and cleared only on success, so a process that dies
     * mid-upload still owes it. The opposite order would mark the work done by having started.
     */
    val signalPreKeysOwed = rxPrefs.getBoolean("signalPreKeysOwed", false)

    /**
     * Whether Desktop Sync serves over TLS with a certificate this phone made for itself.
     *
     * ⚠ **Off by default, and that is not timidity.** Turning it on changes the scheme, so a
     * browser already paired needs the link again, and every visit begins with a full-page
     * certificate warning that has to be clicked through -- the browser correctly reporting
     * that nothing vouches for this phone but itself.
     *
     * What it buys is the one thing plain HTTP cannot: a **secure context**, which is what a
     * browser requires before it will give a page the microphone. Recording a voice note from
     * the desktop is impossible without it, whatever the page does.
     */
    val desktopSyncTls = rxPrefs.getBoolean("desktopSyncTls", false)

    /**
     * Whether the server says this account's primary device has gone idle.
     *
     * The warning that comes before a linked device is unlinked for it. Signal keeps the same
     * fact as `hasInactivePrimaryDeviceAlert` and shows it only on a linked device.
     */
    val signalPrimaryIdle = rxPrefs.getBoolean("signalPrimaryIdle", false)
    /**
     * Why the server last refused this device, or blank if it has not.
     *
     * Persisted rather than held in memory because the condition is permanent until someone
     * acts on it: once the account owner removes this linked device the credentials never
     * come back, and a reason that lived only in a state object would vanish on the next
     * restart -- leaving a phone that silently receives nothing and says nothing about it.
     */
    val signalRejected = rxPrefs.getString("signalRejected", "")
    /**
     * Whether Signal's own status check last said Signal is down. Signal keeps the same fact
     * as `MiscellaneousValues.serviceOutage` (TextSecurePreferences, until d57b928c6f removed
     * it), set by `ServiceOutageDetectionJob`.
     */
    val signalServiceOutage = rxPrefs.getBoolean("signalServiceOutage", false)
    /** When that check last got an answer. Signal asks at most once a minute. */
    val signalOutageCheckedAt = rxPrefs.getLong("signalOutageCheckedAt", 0L)
    /**
     * What became of the copies of the account's own sends from its other devices: counts and
     * the last short reason, one line. Kept and read by `SentCopyLedger`; never message text,
     * numbers or names.
     */
    val signalSentCopies = rxPrefs.getString("signalSentCopies", "")

    /**
     * Which way this phone's group sends went: counts and the last short reason, one line.
     * Kept and read by `GroupRouteLedger`; never message text, numbers or names.
     */
    val signalGroupRoutes = rxPrefs.getString("signalGroupRoutes", "")

    /**
     * The Signal messages that would not decrypt, split by whose they were and what was done
     * about them: counts, a device number, an exception's class and times, one line. Kept and
     * read by `UnreadLedger`; never message text, numbers or names.
     */
    val signalUnread = rxPrefs.getString("signalUnread", "")
    /**
     * Whether reading a Signal message tells the sender. Off by default: Signal has its
     * own read-receipt setting which cannot be read from here, and sending them when the
     * user has chosen not to would share something they declined to share.
     */
    val signalReadReceipts = rxPrefs.getBoolean("signalReadReceipts", false)

    /**
     * Whether typing is shown and sent on Signal. The account's setting, like read receipts:
     * it arrives in the configuration sync and is not changed from here. On until the account
     * says otherwise, which is Signal's own default.
     */
    val signalTypingIndicators = rxPrefs.getBoolean("signalTypingIndicators", true)

    /** A Signal pin or unpin made here that has not reached the account's records yet. */
    val signalPinsDirty = rxPrefs.getBoolean("signalPinsDirty", false)

    /** Whether this phone's pins have been merged with the account's once. */
    val signalPinsMerged = rxPrefs.getBoolean("signalPinsMerged", false)

    /** Text conversations accepted as message requests, by thread id. See SmsRequests. */
    val smsAcceptedRequests = rxPrefs.getStringSet("smsAcceptedRequests", emptySet())

    /**
     * Scheduled Signal messages that were tried and did not go, as "<id>:<due time>". They stay
     * in Scheduled for the person to send or change, and the catch-up that sends past-due
     * messages passes them over rather than sending them again on its own. See
     * [com.wanderwildwood.kotozute.interactor.ScheduledSignalResult].
     */
    val scheduledSignalNotSent = rxPrefs.getStringSet("scheduledSignalNotSent", emptySet())

    /** Text messages pinned in their conversations, by thread id. See SmsPins. */
    val smsPinnedMessages = rxPrefs.getString("smsPinnedMessages", "{}")

    /**
     * Whether Signal threads sit in the one conversation list alongside SMS. On by default:
     * a conversation is a conversation, and which rail it arrived on is the badge's job to
     * say. Off keeps two lists, crossed by the badge in each list's toolbar, for anyone who
     * would rather not have them mixed.
     */
    val signalWeave = rxPrefs.getBoolean("signalWeave", true)

    /**
     * With the lists kept apart, whether the app opens on the Signal one. Only read while
     * [signalWeave] is off: woven, there is one list and nothing to choose between.
     */
    val signalOpensFirst = rxPrefs.getBoolean("signalOpensFirst", false)

    /**
     * In the one list, whether the rail marker goes on SMS rows instead of Signal ones. Off
     * marks Signal, which suits an inbox that is mostly texts; on suits one that is mostly
     * Signal, where a marker on nearly every row says nothing. Only read while [signalWeave]
     * is on: kept apart, each list is one rail and nothing in it needs marking.
     */
    val markSmsRows = rxPrefs.getBoolean("markSmsRows", false)

    /**
     * The app every attach button asks for files, by package; empty for Android's own picker.
     * Chosen here because Android offers no "always" for it: its own picker outranks every
     * other app that can answer. See `FilePicker`.
     */
    val filePicker = rxPrefs.getString("filePicker", "")

    /**
     * Whether that choice has been made, here or in Settings. Until it has, the first press of
     * an attach button on a phone with another files app offers the choice once.
     */
    val filePickerAsked = rxPrefs.getBoolean("filePickerAsked", false)

    /** When the account's discoverability was last told to the server again. See SignalStore.refreshDiscoverability. */
    val signalDiscoverabilityRefreshedAt = rxPrefs.getLong("signalDiscoverabilityRefreshedAt", 0L)

    /** The setup guide has been through, or skipped; it is not offered again unasked. */
    val setupSeen = rxPrefs.getBoolean("setupSeen", false)

    /** The newest DuraSpeed stop already told about; see feature.main.DuraSpeed. */
    val duraSpeedWarnedAt = rxPrefs.getLong("duraSpeedWarnedAt", 0L)

    /**
     * This account's own number and ACI, copied out of the protocol store once it is open, for
     * the conversation list -- which runs on the main thread and would otherwise open the store
     * there to find Note to Self. See SignalRepository.selfCached.
     */
    val signalSelfNumberCache = rxPrefs.getString("signalSelfNumberCache", "")
    val signalSelfAciCache = rxPrefs.getString("signalSelfAciCache", "")

    /** Said to be switched on in DuraSpeed's list. The list cannot be read, so this is the person's word. */
    val duraSpeedAllowed = rxPrefs.getBoolean("duraSpeedAllowed", false)

    /** The Signal list's own tab, 0 all or 1 groups. Kept apart from the SMS list's. */
    val signalConversationFilter = rxPrefs.getInteger("signalConversationFilter", 0)

    /**
     * Whether the offer to fetch the account's contact list has been made.
     *
     * Asked once and never again, whatever the answer. A linked device's first impression is
     * a list of service ids where names should be, because a modern Signal keeps its contacts
     * somewhere this phone will not read unasked -- reading it fetches the account's own key
     * material, which is not something to do on a guess. Offering it once is the difference
     * between a choice and a setting nobody finds; offering it twice is nagging.
     */
    val signalContactsOffered = rxPrefs.getBoolean("signalContactsOffered", false)

    /**
     * Whether to hold the Signal connection open in the background.
     *
     * Off, the stream lives only as long as the app's process does -- which is however long
     * Android feels like, so a message arrives when something next wakes the app rather than
     * when it was sent. A periodic sync bounds that; it does not remove it.
     *
     * On, a foreground service owns the connection and messages arrive as they are sent. The
     * price is a permanent notification, which on this phone is a real cost and the reason
     * this is a choice rather than a default.
     */
    val signalKeepConnected = rxPrefs.getBoolean("signalKeepConnected", false)

    /**
     * A SOCKS5 proxy for everything this app says to Signal -- Orbot's port, for Tor. Off by
     * default, and off means every connection is made exactly as it was before the setting
     * existed. Read once at startup by `QKApplication` (through the same keys, before this
     * object exists) and again by the data layer whenever Settings changes it.
     *
     * The address is kept while the switch is off, so turning it back on needs no retyping.
     */
    val signalProxyEnabled = rxPrefs.getBoolean(SIGNAL_PROXY_ENABLED, false)
    val signalProxyHost = rxPrefs.getString(SIGNAL_PROXY_HOST, SIGNAL_PROXY_DEFAULT_HOST)
    val signalProxyPort = rxPrefs.getInteger(SIGNAL_PROXY_PORT, SIGNAL_PROXY_DEFAULT_PORT)

    /**
     * Group messages sent the way they went before sender keys: the group read from Signal
     * before every send and each member sent their own copy. Off by default. Slower and more
     * likely to meet Signal's rate limit, so only for when a group message stops arriving for
     * somebody. Read by `SenderKeySwitch` on every group send.
     */
    val signalGroupsOneByOne = rxPrefs.getBoolean(SIGNAL_GROUPS_ONE_BY_ONE, false)

    /**
     * Signal threads tied to an SMS conversation by hand, as JSON: {"direct:<aci>": <id>}.
     *
     * The badge finds the other rail by phone number and only by phone number, because
     * two rails on two different numbers may be two conversations on purpose. That leaves
     * the case where Signal shares no number at all -- a contact with phone-number privacy
     * on gives an ACI and nothing else -- and then there is no way across at all, in
     * either direction, however obvious the pairing is to the person reading them.
     *
     * This is that person saying so. Nothing here is inferred.
     *
     * A preference rather than a Realm object: it is a handful of small pairs, and a
     * schema migration is a far larger risk than that is worth.
     */
    val signalThreadLinks = rxPrefs.getString("signalThreadLinks", "{}")
    val textSize = rxPrefs.getInteger("textSize", TEXT_SIZE_LARGE)
    val blockingManager = rxPrefs.getInteger("blockingManager", BLOCKING_MANAGER_QKSMS)
    val drop = rxPrefs.getBoolean("drop", false)
    val blockNonContacts = rxPrefs.getBoolean("blockNonContacts", false)
    /** How fast voice messages play, in tenths: 10 is as they were spoken. */
    val voiceSpeedTenths = rxPrefs.getInteger("voiceSpeedTenths", 10)
    val silentNotContact = rxPrefs.getBoolean("silentNotContact", false)
    val notifAction1 = rxPrefs.getInteger("notifAction1", NOTIFICATION_ACTION_READ)
    val notifAction2 = rxPrefs.getInteger("notifAction2", NOTIFICATION_ACTION_REPLY)
    val notifAction3 = rxPrefs.getInteger("notifAction3", NOTIFICATION_ACTION_NONE)
    val qkreply = rxPrefs.getBoolean("qkreply", Build.VERSION.SDK_INT < Build.VERSION_CODES.N)
    val qkreplyTapDismiss = rxPrefs.getBoolean("qkreplyTapDismiss", true)
    val sendDelay = rxPrefs.getInteger("sendDelay", SEND_DELAY_NONE)
    val swipeRight = rxPrefs.getInteger("swipeRight", SWIPE_ACTION_ARCHIVE)
    val swipeLeft = rxPrefs.getInteger("swipeLeft", SWIPE_ACTION_ARCHIVE)
    val autoEmoji = rxPrefs.getBoolean("autoEmoji", true)
    val delivery = rxPrefs.getBoolean("delivery", false)
    val readReceipts = rxPrefs.getBoolean("readReceipts", false)
    val signature = rxPrefs.getString("signature", "")
    // Off keeps the wording for later; clearing the signature was the only way to stop it.
    val signatureEnabled = rxPrefs.getBoolean("signatureEnabled", true)

    /** The signature messages go out with now: empty while it is switched off. */
    fun activeSignature(): String = if (signatureEnabled.get()) signature.get() else ""
    val unicode = rxPrefs.getBoolean("unicode", false)
    val mobileOnly = rxPrefs.getBoolean("mobileOnly", false)
    val autoDelete = rxPrefs.getInteger("autoDelete", 0)
    val longAsMms = rxPrefs.getBoolean("longAsMms", false)
    val mmsSize = rxPrefs.getInteger("mmsSize", -1)
    /** How large a photo goes out over Signal: 0 standard, 1 high (Signal's SentMediaQuality codes). */
    val signalPhotoQuality = rxPrefs.getInteger("signalPhotoQuality", 0)
    val messageLinkHandling = rxPrefs.getInteger("messageLinkHandling", MESSAGE_LINK_HANDLING_ASK)
    val disableScreenshots = rxPrefs.getBoolean("disableScreenshots", false)
    val logging = rxPrefs.getBoolean("logging", false)
    val unreadAtTop = rxPrefs.getBoolean("unreadAtTop", false)
    /**
     * Signal's "Keep muted chats archived": a muted conversation stays archived when a message
     * arrives; any other is brought back. The Signal account's own setting when Signal is on.
     */
    val keepMutedArchived = rxPrefs.getBoolean("keepMutedArchived", false)
    /** Groups and message requests only in their own tabs; the first tab is then "People". */
    val allOnlyPeople = rxPrefs.getBoolean("allOnlyPeople", false)
    /** No tabs above the conversations: one list, holding everything, groups and requests included. */
    val hideTabs = rxPrefs.getBoolean("hideTabs", false)
    /**
     * No notification for a text that is a message request (see SmsRequests): somebody not in
     * the address book, in a conversation this phone has never written into. The text is still
     * kept, under Unknown.
     */
    val silenceUnknownSenders = rxPrefs.getBoolean("silenceUnknownSenders", false)
    /**
     * Delete puts a conversation in Deleted for 30 days instead of removing it at once.
     * On by default: a conversation deleted by mistake was gone with nothing to bring it back.
     */
    val keepDeleted = rxPrefs.getBoolean("keepDeleted", true)
    /**
     * Reply while moving: a contact's message is answered by itself while the phone is going
     * faster than a bicycle. Off until somebody asks for it; [movingReplyText] is blank for the
     * wording the app comes with. The last three are its own notes: who was answered and when,
     * when the phone was last found standing still, and which messages went out this way.
     */
    val movingReply = rxPrefs.getBoolean("movingReply", false)
    val movingReplyTexts = rxPrefs.getBoolean("movingReplyTexts", true)
    val movingReplySignal = rxPrefs.getBoolean("movingReplySignal", true)
    val movingReplyText = rxPrefs.getString("movingReplyText", "")
    val movingReplyAnswered = rxPrefs.getString("movingReplyAnswered", "")
    val movingReplyStill = rxPrefs.getLong("movingReplyStill", 0L)
    val movingReplySent = rxPrefs.getString("movingReplySent", "")
    /** Whether the unread count is handed to Glance for the lock screen. */
    val lockScreen = rxPrefs.getBoolean("lockScreen", true)
    val conversationFilter = rxPrefs.getInteger("conversationFilter", CONVERSATION_FILTER_ALL)

    init {
        // Migrate from old night mode preference to new one, now that we support android Q night mode
        val nightModeSummary = rxPrefs.getInteger("nightModeSummary")
        if (nightModeSummary.isSet) {
            nightMode.set(when (nightModeSummary.get()) {
                0 -> NIGHT_MODE_OFF
                1 -> NIGHT_MODE_ON
                2 -> NIGHT_MODE_AUTO
                else -> NIGHT_MODE_OFF
            })
            nightModeSummary.delete()
        }
    }

    /**
     * Returns a stream of preference keys for changing preferences
     */
    val keyChanges: Observable<String> = Observable.create<String> { emitter ->
        // Making this a lambda would cause it to be GCd
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null)
                emitter.onNext(key)
        }

        emitter.setCancellable {
            sharedPrefs.unregisterOnSharedPreferenceChangeListener(listener)
        }

        sharedPrefs.registerOnSharedPreferenceChangeListener(listener)
    }.share()

    fun theme(
        recipientId: Long = 0,
        default: Int = rxPrefs.getInteger("theme", 0xFF000000.toInt()).get()
    ): Preference<Int> {
        return when (recipientId) {
            0L -> rxPrefs.getInteger("theme", 0xFF000000.toInt())
            else -> rxPrefs.getInteger("theme_$recipientId", default)
        }
    }

    fun notifications(threadId: Long = 0): Preference<Boolean> {
        val default = rxPrefs.getBoolean("notifications", true)

        return when (threadId) {
            0L -> default
            else -> rxPrefs.getBoolean("notifications_$threadId", default.get())
        }
    }

    /** "Only notify for chats I choose". See [QuietChats]. */
    val notifyOnlyChosen = rxPrefs.getBoolean(NOTIFY_ONLY_CHOSEN, false)

    /** The chosen ones, as [QuietChats] names them. Kept when the switch goes off. */
    private val notifyChosen = rxPrefs.getStringSet(NOTIFY_CHOSEN, emptySet())

    /** Whether this text conversation makes no notification. */
    fun isTextQuiet(threadId: Long): Boolean = QuietChats.isQuiet(
        notifyOnlyChosen.get(), notifyChosen.get(), QuietChats.textKey(threadId), !notifications(threadId).get()
    )

    /** Whether this Signal conversation makes no notification; [muted] is the account's own mute. */
    fun isSignalQuiet(threadKey: String, muted: Boolean): Boolean = QuietChats.isQuiet(
        notifyOnlyChosen.get(), notifyChosen.get(), QuietChats.signalKey(threadKey), muted
    )

    /**
     * Mute or unmute on a text conversation. While only chosen chats notify, muting is taking
     * the choice back and leaves the conversation's own mute alone.
     */
    fun setTextQuiet(threadId: Long, quiet: Boolean) {
        if (notifyOnlyChosen.get()) choose(QuietChats.textKey(threadId), !quiet)
        if (!quiet || !notifyOnlyChosen.get()) notifications(threadId).set(!quiet)
    }

    /** The choice alone. The account's mute is the repository's to change. */
    fun chooseSignal(threadKey: String, chosen: Boolean) = choose(QuietChats.signalKey(threadKey), chosen)

    @Synchronized
    private fun choose(key: String, chosen: Boolean) {
        val now = notifyChosen.get()
        // A new set each time: the stored one must never be changed in place.
        notifyChosen.set(if (chosen) now + key else now - key)
    }

    /**
     * Whether an arriving text leaves this archived conversation archived: [keepMutedArchived]
     * is on and the conversation is muted. A text conversation is muted when its own
     * notifications have been switched off -- not when they are all off app-wide, which is
     * not a choice about this one.
     */
    fun keepsArchived(threadId: Long): Boolean =
        keepMutedArchived.get() &&
            rxPrefs.getBoolean("notifications_$threadId").let { it.isSet && !it.get() }

    fun notificationPreviews(threadId: Long = 0): Preference<Int> {
        val default = rxPrefs.getInteger("notification_previews", 0)

        return when (threadId) {
            0L -> default
            else -> rxPrefs.getInteger("notification_previews_$threadId", default.get())
        }
    }

    fun wakeScreen(threadId: Long = 0): Preference<Boolean> {
        val default = rxPrefs.getBoolean("wake", false)

        return when (threadId) {
            0L -> default
            else -> rxPrefs.getBoolean("wake_$threadId", default.get())
        }
    }

    fun vibration(threadId: Long = 0): Preference<Boolean> {
        val default = rxPrefs.getBoolean("vibration", true)

        return when (threadId) {
            0L -> default
            else -> rxPrefs.getBoolean("vibration$threadId", default.get())
        }
    }

    fun ringtone(threadId: Long = 0): Preference<String> {
        val default = rxPrefs.getString("ringtone", Settings.System.DEFAULT_NOTIFICATION_URI.toString())

        return when (threadId) {
            0L -> default
            else -> rxPrefs.getString("ringtone_$threadId", default.get())
        }
    }
}
