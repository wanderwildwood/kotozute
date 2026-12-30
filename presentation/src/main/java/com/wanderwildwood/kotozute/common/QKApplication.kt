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
package com.wanderwildwood.kotozute.common

import com.wanderwildwood.kotozute.feature.desktopsync.ContactsQuestion
import com.wanderwildwood.kotozute.feature.signal.SignalStreamService
import com.wanderwildwood.kotozute.signalstore.SignalForeground
import com.wanderwildwood.kotozute.worker.SignalSyncWorker
import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.os.Bundle
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import android.os.Build
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import com.uber.rxdogtag.RxDogTag
import com.uber.rxdogtag.autodispose.AutoDisposeConfigurer
import dagger.android.AndroidInjector
import dagger.android.DispatchingAndroidInjector
import dagger.android.HasActivityInjector
import dagger.android.HasBroadcastReceiverInjector
import dagger.android.HasServiceInjector
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.util.CrashLog
import com.wanderwildwood.kotozute.common.util.FileLoggingTree
import com.wanderwildwood.kotozute.injection.AppComponentManager
import com.wanderwildwood.kotozute.injection.appComponent
import com.wanderwildwood.kotozute.interactor.SpeakThreads
import com.wanderwildwood.kotozute.manager.ReferralManager
import com.wanderwildwood.kotozute.migration.QkMigration
import com.wanderwildwood.kotozute.BuildConfig
import com.wanderwildwood.kotozute.migration.QkRealmMigration
import com.wanderwildwood.kotozute.util.NightModeManager
import com.wanderwildwood.kotozute.worker.BackupWorker
import com.wanderwildwood.kotozute.worker.HousekeepingWorker
import io.realm.Realm
import io.realm.RealmConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import com.wanderwildwood.kotozute.common.util.LibsignalSmokeTest
import com.wanderwildwood.kotozute.common.util.RealmEncryption

class QKApplication : Application(), HasActivityInjector, HasBroadcastReceiverInjector, HasServiceInjector {

    /**
     * Inject these so that they are forced to initialize
     */
    @Suppress("unused")
    @Inject lateinit var qkMigration: QkMigration

    @Inject lateinit var dispatchingActivityInjector: DispatchingAndroidInjector<Activity>
    @Inject lateinit var dispatchingBroadcastReceiverInjector: DispatchingAndroidInjector<BroadcastReceiver>
    @Inject lateinit var dispatchingServiceInjector: DispatchingAndroidInjector<Service>
    @Inject lateinit var fileLoggingTree: FileLoggingTree
    @Inject lateinit var nightModeManager: NightModeManager
    @Inject lateinit var realmMigration: QkRealmMigration
    @Inject lateinit var referralManager: ReferralManager
    @Inject lateinit var workerFactory: WorkerFactory
    @Inject lateinit var prefs: com.wanderwildwood.kotozute.util.Preferences
    @Inject lateinit var signalRepo: com.wanderwildwood.kotozute.repository.SignalRepository
    @Inject lateinit var signalNotifications: com.wanderwildwood.kotozute.feature.signal.SignalNotifications
    @Inject lateinit var messageRepo: com.wanderwildwood.kotozute.repository.MessageRepository
    @Inject lateinit var syncRepo: com.wanderwildwood.kotozute.repository.SyncRepository
    @Inject lateinit var conversationRepo: com.wanderwildwood.kotozute.repository.ConversationRepository
    @Inject lateinit var updateScheduledMessageAlarms: com.wanderwildwood.kotozute.interactor.UpdateScheduledMessageAlarms
    @Inject lateinit var purgeDeleted: com.wanderwildwood.kotozute.interactor.PurgeDeleted

    /**
     * The message database is not being opened. Everything [onCreate] would have done after
     * this point is skipped, and whatever screen is asked for shows
     * [com.wanderwildwood.kotozute.feature.locked.MessagesLockedActivity] instead, which says
     * what happened and what can be done about it.
     *
     * Realm still needs a database to hand out, because receivers and workers keep running
     * and would crash without one. It gets an empty one that lives in memory and is gone with
     * the process; the file on disk, if there is one, is not opened, moved or written.
     * Signal does not connect in this state (see [MessageStoreGate]).
     */
    private fun refuseMessageStore(refusal: RealmEncryption.Refusal?) {
        Timber.e("realm: not opening the message database (%s); showing the locked screen", refusal)
        com.wanderwildwood.kotozute.util.MessageStoreGate.blocked = true
        Realm.setDefaultConfiguration(
            RealmConfiguration.Builder()
                .name(com.wanderwildwood.kotozute.common.util.LockedPlaceholder.NAME)
                .inMemory()
                .schemaVersion(QkRealmMigration.SCHEMA_VERSION)
                .build()
        )
        // Receivers and workers still run and ask for WorkManager, which this app builds by
        // hand further down onCreate -- a point this start never reaches. The two jobs that
        // compare files on disk with what the database holds, and delete the difference, do
        // nothing while the gate is set: against an empty database everything is an orphan.
        runCatching {
            WorkManager.initialize(this, Configuration.Builder().setWorkerFactory(workerFactory).build())
            workManagerStarted = true
        }.onFailure { Timber.w(it, "work manager: could not start while the message database is locked") }
        // Null refusal: the passphrase lock, not a keystore fault.
        val shown: Class<out android.app.Activity> =
            if (refusal == null) com.wanderwildwood.kotozute.feature.lock.UnlockActivity::class.java
            else com.wanderwildwood.kotozute.feature.locked.MessagesLockedActivity::class.java
        refusedRedirect = object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                if (shown.isInstance(activity)) return
                activity.startActivity(
                    if (refusal == null) com.wanderwildwood.kotozute.feature.lock.UnlockActivity.intent(activity)
                    else com.wanderwildwood.kotozute.feature.locked.MessagesLockedActivity.intent(activity, refusal)
                )
                activity.finish()
            }
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        }
        registerActivityLifecycleCallbacks(refusedRedirect)
    }

    override fun onCreate() {
        super.onCreate()
        // The memory wiper's own process (WipeMemoryJob): it needs none of the app, and
        // starting the app in it would put back into memory what it is there to clear.
        if (getProcessName().endsWith(":wipe")) return

        // set translated "no messages" string for speakThreads interactor
        SpeakThreads.setNoMessagesString(getString(R.string.speak_no_messages))
        // What a Signal person with no name, number or username is called, everywhere.
        com.wanderwildwood.kotozute.signal.SignalName.setUnknown(getString(R.string.signal_unknown_person))

        // ⚠ Before `appComponent.inject`, and that is the point. Dagger builds the Signal
        // repository while injecting, which opens the encrypted protocol store, which runs any
        // pending schema migration -- all of it *before* a tree exists to hear it. Measured on
        // hardware: the store is keyed 1.8 seconds before the first line that reaches logcat.
        //
        // So schema v32 migrated a live store on a Kompakt and said nothing, in a database
        // whose own documentation says an unhandled upgrade must be loud. The loud part still
        // works -- a failed migration throws and takes startup with it -- but the record of a
        // *successful* one was unreachable in a release build, which is the only build on a
        // phone.
        //
        // The console tree needs nothing, so it goes first and the migration has somewhere to
        // land. The file tree still needs `fileLoggingTree` injected, so it follows below.
        //
        // ⛔ Debug builds only. This was planted in every build, which sent every Timber line
        // to the system log on a release build too -- and Signal's own service code logs
        // through Timber here (SignalServiceLog), so that was the service layer's whole
        // commentary, readable by anything allowed to read the system log. A release build
        // now writes to the system log only a crash and a few fixed lines that carry no message,
        // number or key (the e-ink display mode, MMS parse errors). The log somebody switches on
        // in Settings is the file tree below and works as before; the cost is that it starts
        // after injection, so the protocol store's migration lines are not in it.
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())

        // ⚠ Before `appComponent.inject`, for the same reason the tree above is: Dagger builds
        // the Signal repository while injecting, and the stores it builds take a network
        // configuration and keep it. Set after that point, this would move the register screen
        // to staging while the message socket stayed on production -- the incoherent state
        // `SignalNetworkConfig.environment` documents and exists to prevent.
        //
        // ⛔ Read directly rather than through the injected `Preferences`, which does not
        // exist yet at this point. Through `PreferenceManager.getDefaultSharedPreferences`
        // and not a filename of our own, because that is exactly what `AppModule:108`
        // hands `Preferences` -- a guessed filename would read a file nothing writes and
        // answer false for ever.
        // `SignalNetworkConfig` refuses staging in a release build whatever this says.
        @Suppress("DEPRECATION")
        val staging = android.preference.PreferenceManager
            .getDefaultSharedPreferences(this)
            .getBoolean("signalStaging", false)
        if (staging) {
            com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.environment =
                com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.Environment.STAGING
            Timber.w("signal: talking to STAGING servers, not real Signal")
        }
        // The SOCKS proxy, for the same reason and at the same moment: before anything opens a
        // connection, so not one of them goes out direct while the setting says otherwise.
        // Off -- the default -- leaves every connection exactly as it was.
        @Suppress("DEPRECATION")
        com.wanderwildwood.kotozute.signalstore.SignalNetworkConfig.setSocks(
            com.wanderwildwood.kotozute.signalstore.SocksSetting.read(
                android.preference.PreferenceManager.getDefaultSharedPreferences(this)
            )
        )

        // ⚠ Before anything else can die. There is no crash reporting in this app on purpose,
        // which leaves a crash on somebody else's phone invisible -- "it closed itself" is the
        // whole of the evidence they can give. This writes the trace to private storage on the
        // dying thread, where the person can read it and decide whether to send it; see
        // [CrashLog]. Installed here so a failure during the rest of onCreate is caught too.
        CrashLog.install(this, BuildConfig.VERSION_NAME)

        AppComponentManager.init(this)
        appComponent.inject(this)

        // ⚠ First, before anything that might have something to say. This used to sit near the
        // end of onCreate, after the Signal socket had been started and the first contacts and
        // configuration requests had gone -- so with no tree planted, every one of those log
        // calls went nowhere. In a release build that is the only channel there is, and the
        // lines lost were exactly the ones about what this device asks the account for at
        // startup: the hardest part of the app to reason about and the part that logs the most
        // about itself.
        //
        // Found by reading a log that was missing a line the code plainly writes, and nearly
        // explained away as an R8 artefact instead.
        //
        // It needs `appComponent.inject` above it for `fileLoggingTree`, and nothing else --
        // in a debug build the console half is already planted above, before injection, so
        // that the protocol store's migration has somewhere to log.
        Timber.plant(fileLoggingTree)

        Realm.init(this)

        // One builder, used three times: to read the plaintext database during the one-time
        // conversion, to prove the encrypted copy opens, and to install the real thing. They
        // have to agree on schema and migration or the conversion would be reading a
        // different database from the one the app goes on to use.
        val realmConfig = {
            RealmConfiguration.Builder()
                    .compactOnLaunch()
                    .migration(realmMigration)
                    .schemaVersion(QkRealmMigration.SCHEMA_VERSION)
        }

        // The passphrase lock (Molly's; optional, off by default). Locked means nothing below
        // may run: the keys it needs are covered until the passphrase is given. The same
        // refused state as a keystore that will not answer, with the unlock screen in front
        // instead of the "messages are locked" one; [unlocked] runs the rest.
        if (com.wanderwildwood.kotozute.lock.AppLock.isLocked(this)) {
            lockedRealmConfig = realmConfig
            refuseMessageStore(null)
            return
        }
        openAndStart(realmConfig)
    }

    /** Set while the app waits for its passphrase; what [unlocked] opens the database with. */
    private var lockedRealmConfig: (() -> RealmConfiguration.Builder)? = null
    private var refusedRedirect: ActivityLifecycleCallbacks? = null
    private var workManagerStarted = false

    /**
     * The passphrase was right ([com.wanderwildwood.kotozute.lock.AppLock.unlock] returned
     * true). Opens the database and starts everything a normal start would have, in this
     * process -- the lock key exists only here, so a restart would lock again.
     */
    fun unlocked() {
        val config = lockedRealmConfig ?: return
        lockedRealmConfig = null
        refusedRedirect?.let(::unregisterActivityLifecycleCallbacks)
        refusedRedirect = null
        com.wanderwildwood.kotozute.util.MessageStoreGate.blocked = false
        openAndStart(config)
        // Boot set the scheduled-text alarms from the empty locked placeholder: set them again.
        runCatching { updateScheduledMessageAlarms.execute(Unit) }
            .onFailure { Timber.w(it, "lock: could not set scheduled-message alarms after unlock") }
        Thread {
            runCatching { com.wanderwildwood.kotozute.lock.LockedArrivals.bringIn(this, syncRepo, conversationRepo) }
                .onFailure { Timber.w(it, "lock: bringing in texts that arrived while locked") }
        }.also { it.isDaemon = true }.start()
    }

    private fun openAndStart(realmConfig: () -> RealmConfiguration.Builder) {
        val key = RealmEncryption.keyOrNull(this)

        // ⛔ No key is no longer "carry on unencrypted". A database is never created without
        // encryption, and an encrypted one is never swapped for an unencrypted one; the app
        // stops on one screen that says what happened instead. The single exception is a file
        // that was never encrypted, which is still opened as it is. See
        // [RealmEncryption.refusal] for the three cases.
        RealmEncryption.refusal(this, key)?.let { refusal ->
            refuseMessageStore(refusal)
            return
        }

        // What an earlier start on the locked screen left on disk. This start opens the real
        // database, so nothing is using it. Four exact names; see [LockedPlaceholder].
        runCatching { com.wanderwildwood.kotozute.common.util.LockedPlaceholder.remove(filesDir) }
            .onFailure { Timber.w(it, "realm: could not clear the locked screen's placeholder") }

        if (key != null) RealmEncryption.encryptExistingRealm(this, key, realmConfig)

        // Ask what is actually on disk rather than assuming the conversion ran. It declines
        // rather than risks anything, and opening a plaintext file with a key fails just as
        // surely as opening an encrypted one without.
        Realm.setDefaultConfiguration(
                realmConfig()
                        .apply { if (key != null && RealmEncryption.isEncrypted(this@QKApplication)) encryptionKey(key) }
                        .build()
        )

        // A file that will not open although its key is right (or it has none) is set aside,
        // never deleted, and the app starts on an empty database: SMS can be filled again from
        // the phone's own store, and an app that will not open cannot receive a text.
        //
        // ⚠ **Except when the file is only newer than this build.** That failure looks
        // identical here and is the opposite case: nothing is damaged, and installing the
        // build that wrote it gets everything back. A database that can still be opened is
        // left exactly where it is -- this refuses to start instead, which is a state somebody
        // can get out of.
        //
        // The throwable is logged either way. It was swallowed before, so after the fact
        // there was no way to tell a damaged file from an older APK being installed.
        val failure = runCatching { Realm.getDefaultInstance().use { it.isEmpty } }.exceptionOrNull()
        if (failure != null) {
            val onDisk = RealmEncryption.versionRefusedAsNewer(failure)
                ?: RealmEncryption.schemaVersionOnDisk(key.takeIf { RealmEncryption.isEncrypted(this) })
            if (onDisk != null && onDisk > QkRealmMigration.SCHEMA_VERSION) {
                Timber.e(
                    failure,
                    "realm: the database is at v%d and this build understands v%d -- keeping it, " +
                        "install the newer build to read it again",
                    onDisk, QkRealmMigration.SCHEMA_VERSION
                )
                throw IllegalStateException(
                    "This database was written by a newer version of this app (v$onDisk; " +
                        "this build reads v${QkRealmMigration.SCHEMA_VERSION}). Install that " +
                        "version again -- nothing has been deleted."
                )
            }
            Timber.e(failure, "realm: cannot open the database; setting it aside")
            if (!RealmEncryption.setAsideUnreadableRealm(this, forgetKey = false)) {
                throw IllegalStateException(
                    "The message database would not open and could not be moved aside. " +
                        "Nothing has been deleted.",
                    failure
                )
            }
            // The empty database that replaces it is encrypted or it is not made at all.
            if (key == null) {
                refuseMessageStore(RealmEncryption.Refusal.NO_KEY_FOR_NEW)
                return
            }
            // With no file left this only records that what comes next is encrypted.
            RealmEncryption.encryptExistingRealm(this, key, realmConfig)
            Realm.setDefaultConfiguration(realmConfig().encryptionKey(key).build())
        }

        qkMigration.performMigration()

        // The relay can't survive process death, so bring it back if it was left on: the switch
        // stays on across reboots, updates and the system stopping the app until the user
        // switches it off. Android 12 may refuse this start from the background; the boot and
        // update receivers, START_STICKY and opening the app are the other ways back.
        runCatching { com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncService.resumeIfOn(this, prefs) }
            .onFailure { Timber.w(it, "Desktop Sync: could not check the switch at start") }

        // Without this the Signal stream only ran while its screen was open, so a
        // message arriving with the app closed was not picked up until the next time
        // someone went looking -- which defeats the point of holding the stream open at all.
        // Subscribed unconditionally. Gating this on the preference meant that switching
        // Signal on for the first time started the stream but left nothing listening to
        // announce what arrived -- silent until the next launch, which is exactly the
        // session someone has just finished setting it up in. Posting is still gated,
        // inside the notifier.
        // Anything still claiming to be sending cannot be: whatever was sending it is gone with
        // the process that started it. Left alone the row says "Sending…" for the life of the
        // install, and the retry the conversation offers is only for a *failed* message -- so
        // there is nothing to press and no sign anything went wrong. Marked failed here, which
        // is what makes it retryable.
        //
        // Off the main thread, and never able to stop the app starting, for the same reason
        // everything below is guarded.
        //
        // Then once more, when the youngest of those has had its full wait. A send cut off
        // seconds before this process started -- an update installed while a message was
        // going, say -- is too young for the first look to call stuck, and without a second
        // one it says "Sending…" until the app next starts, which may be days.
        Thread {
            runCatching { messageRepo.failStuckSends() }
                .onFailure { Timber.w(it, "could not check for messages stuck sending") }
            runCatching {
                Thread.sleep(com.wanderwildwood.kotozute.repository.MessageRepository.STUCK_SEND_AFTER_MS + STUCK_SEND_RECHECK_SLACK_MS)
                messageRepo.failStuckSends()
            }.onFailure { Timber.w(it, "could not check again for messages stuck sending") }
        }.also { it.isDaemon = true }.start()

        // Signal is a feature of this app; SMS is the app. Nothing in here may be allowed to
        // stop the application being created, because a process that fails to start cannot
        // receive a text either -- which is exactly what happened when the stream service
        // threw on a background start and took every incoming SMS down with it.
        // On its own thread: every line below reaches the protocol store, and the first touch
        // opens it -- seconds of key derivation that used to stand between a tap on the icon and
        // the first screen. Nothing here has to happen before that screen does.
        Thread { runCatching {
        signalNotifications.start()
        // A Signal call that starts ringing brings up the call service, which rings and puts the
        // call screen over the lock screen. Only on the change into ringing: the service
        // follows the call itself from there.
        signalRepo.calls().state()
            .map { (it as? com.wanderwildwood.kotozute.repository.SignalCallState.Ringing)?.peer.orEmpty() }
            .distinctUntilChanged()
            .subscribe(
                { ringingPeer ->
                    // The caller goes with the start, so a refused start can still show the call.
                    if (ringingPeer.isNotEmpty()) {
                        com.wanderwildwood.kotozute.feature.signalcall.SignalCallService
                            .start(this, ringingPeer = ringingPeer)
                    } else {
                        com.wanderwildwood.kotozute.feature.signalcall.SignalCallService.ringingOver(this)
                    }
                },
                { Timber.w(it, "signal calls: watching for a ringing call") }
            )
        if (prefs.signalEnabled.get()) {
            signalRepo.startStream()
            // The stream above is a thread in this process and dies with it, which is for
            // however long Android allows. These two decide what happens after that: the
            // service holds the process open if it was asked to, and the worker bounds the
            // delay if it was not. Both are idempotent, and this runs on every process start
            // -- including the one a BOOT_COMPLETED broadcast creates, which is how Signal
            // comes back after the phone has been off.
            SignalStreamService.sync(this, prefs.signalKeepConnected.get())
        }
        }.onFailure { Timber.w(it, "signal: startup failed, carrying on without it") } }
            .also { it.isDaemon = true }.start()

        // What has had its 30 days in Deleted goes now, and once a day after (the job). A short
        // pause first, as the attachment pass below takes: a Signal conversation's final delete
        // tells the other devices, and that wants the socket this start is still opening.
        runCatching { com.wanderwildwood.kotozute.service.DeletedFolderService.scheduleJob(this) }
            .onFailure { Timber.w(it, "Deleted: could not schedule the daily sweep") }
        GlobalScope.launch(Dispatchers.IO) {
            delay(DELETED_SWEEP_DELAY_MS)
            runCatching { purgeDeleted.execute(Unit) }
                .onFailure { Timber.w(it, "Deleted: the sweep at start failed; the daily one sweeps again") }
        }

        // Disappearing messages have to be swept here, because the phone's copy is the only
        // one there is -- and without this it is the copy that outlives the timer. Reads
        // already hide an expired message, so this is about not keeping it on disk after it
        // stopped being shown.
        //
        // A minute, not the six-hour attachment pass: a Signal timer can be thirty seconds.
        GlobalScope.launch(Dispatchers.IO) {
            while (true) {
                runCatching { signalRepo.purgeExpired() }
                    // The loop is the recovery: this runs again in a minute, so a sweep that
                    // throws delays a disappearing message by one pass rather than leaving it
                    // for ever. Never allowed to break the loop, which would leave every
                    // later expiry unswept too.
                    .onFailure { Timber.w(it, "signal: expiry sweep; the next pass sweeps again") }
                delay(60_000)
            }
        }

        // Attachments that did not arrive the first time. Frequent, because somebody is
        // waiting on a picture and the window is only a day; cheap, because it is one indexed
        // Realm query that finds nothing almost every time. A short pause first so it does not
        // race the socket it needs.
        GlobalScope.launch(Dispatchers.IO) {
            delay(90_000)
            while (true) {
                runCatching { signalRepo.retryPendingAttachments() }
                    // Same shape as the expiry loop above: this *is* the retry, so failing it
                    // costs one ten-minute round and nothing else, as long as the throw never
                    // escapes and ends the loop.
                    .onFailure { Timber.w(it, "signal attachment: retry pass; the next pass retries") }
                delay(10 * 60_000L)
            }
        }

        // The backstop behind that one. Deleting a message asks for its files by name, and a
        // name can be lost -- a row whose attachment list will not parse, a crash between the
        // row going and the file going, a download that lands after its message was withdrawn.
        // This asks the opposite question: what is on disk that no message claims. It is what
        // makes "the picture goes with the words" true rather than usually true.
        //
        // Six hours, and once at startup after a pause. It walks every message row, which is
        // not a thing to do every minute, and an orphan costs only disk until the next pass.
        // Upstream runs the same sweep from a job with a one-day lifespan
        // (`DeleteAbandonedAttachmentsJob`); there is no job queue here, so it is a loop.
        // Attachments that versions before this one stored in the clear are encrypted where
        // they are, a file at a time, while the app carries on reading either form. A short
        // pause so it does not compete with start-up; again after an hour for as long as any
        // are left, which is what a full disk or an interrupted run looks like.
        GlobalScope.launch(Dispatchers.IO) {
            // First, and at once: unencrypted copies a stopped playback left in the cache, and
            // ones staged for another app hours ago. Nothing is playing in a process that
            // has only just started, and nothing plays from a file any more.
            runCatching { signalRepo.cleanWorkingCopies() }
                .onFailure { Timber.w(it, "signal: cleaning working copies") }
            delay(30_000)
            while (true) {
                val left = runCatching { signalRepo.sealStorageAtRest() }
                    .onFailure { Timber.w(it, "signal: encrypting stored attachments") }
                    .getOrDefault(0)
                if (left == 0) break
                delay(60 * 60_000L)
            }
        }

        GlobalScope.launch(Dispatchers.IO) {
            delay(2 * 60_000)
            while (true) {
                runCatching { signalRepo.purgeAbandonedAttachments() }
                    .onFailure { Timber.w(it, "signal: abandoned attachment sweep") }
                delay(6 * 60 * 60_000L)
            }
        }

        GlobalScope.launch(Dispatchers.IO) {
            referralManager.trackReferrer()
        }

        nightModeManager.updateCurrentTheme()

        signalRepo.refresh()

        // Debug only now. This ran in release to answer one question -- whether libsignal's
        // native half survives R8 and loads on the phone -- and that question is answered: it
        // links, loads and does curve arithmetic on the device. Keeping it in a shipped build
        // would mean generating a throwaway identity key on every single launch, and writing
        // the shape of the protocol store into the log, to re-prove something already known.
        // It stays for debug builds, where it is still the fastest way to find out that a
        // dependency bump has broken the native path.
        if (BuildConfig.DEBUG) LibsignalSmokeTest.run(this)

        // configure emoji compatibility with bundled package
        // (bundled library works with no play-services/gsm os versions)
        EmojiCompat.init(BundledEmojiCompatConfig(this)
            .registerInitCallback(object: EmojiCompat.InitCallback() {
                override fun onInitialized() {
                    super.onInitialized()
                    Timber.v("bundled emojicompat initialized")
                }

                override fun onFailed(throwable: Throwable?) {
                    super.onFailed(throwable)
                    Timber.e("bundled emojicompat initialization failed")
                }
            })
        )

        // rxdogtag provides 'look-back' for exceptions in rxjava2 'chains'
        RxDogTag.builder()
                .configureWith(AutoDisposeConfigurer::configure)
                .install()

        // init work manager with custom factory supporting dagger/injection capability
        // Already started when this runs after the passphrase (see refuseMessageStore).
        if (!workManagerStarted) {
            WorkManager.initialize(
                this,
                Configuration.Builder().setWorkerFactory(workerFactory).build()
            )
            workManagerStarted = true
        }
        com.wanderwildwood.kotozute.feature.lock.LockController.watch(this)

        // register, or re-register, housekeeping work manager
        HousekeepingWorker.register(applicationContext)
        // Automatic backups follow their setting: scheduled, rescheduled or cancelled whenever
        // it changes, and put back each time the app starts.
        prefs.backupFrequency.asObservable()
            .distinctUntilChanged()
            .subscribe { frequency -> BackupWorker.sync(applicationContext, frequency) }
        // Earlier builds checked for updates by themselves. This one never does, so clear the
        // job and the notification channel those builds left behind.
        WorkManager.getInstance(applicationContext).cancelUniqueWork("UpdateCheckWorker")
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(android.app.NotificationManager::class.java)
                ?.deleteNotificationChannel("notifications_update")
        }

        // Down here, not up with the rest of the Signal setup: WorkManager's own initialiser
        // is disabled in the manifest and it is built by hand just above, so asking for
        // getInstance() any earlier throws and takes the whole application down with it.
        // And again whenever "Keep Signal connected" changes, since that decides the interval.
        // Settings, setup and the notification's Stop button all flip it; watching the
        // preference catches every one of them.
        prefs.signalKeepConnected.asObservable()
            .distinctUntilChanged()
            .subscribe { keep -> SignalSyncWorker.sync(applicationContext, prefs.signalEnabled.get(), keep) }

        // Whether anything of this app is on screen: Signal's `AppForegroundObserver`, read
        // here by the limit on background storage reads (upstream 0d8785bd33). Counted rather
        // than flagged, because a configuration change stops one activity and starts the next.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                started++
                SignalForeground.set(true)
                // Opening the app brings Desktop Sync back if a background start was refused.
                if (started == 1) {
                    runCatching { com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncService.resumeIfOn(this@QKApplication, prefs) }
                    // A storage read put off while nothing was on screen happens now (upstream
                    // `ApplicationContext.onForeground`, `needsSyncOnForeground`). After the
                    // flag above is set, so the read is not put off a second time.
                    runCatching { signalRepo.onAppForegrounded() }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) SignalForeground.set(false)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            // A browser's question about adding contacts waits for a screen to be asked on.
            override fun onActivityResumed(activity: Activity) = ContactsQuestion.resumed(activity)
            override fun onActivityPaused(activity: Activity) = ContactsQuestion.paused(activity)
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    override fun activityInjector(): AndroidInjector<Activity> {
        return dispatchingActivityInjector
    }

    override fun broadcastReceiverInjector(): AndroidInjector<BroadcastReceiver> {
        return dispatchingBroadcastReceiverInjector
    }

    override fun serviceInjector(): AndroidInjector<Service> {
        return dispatchingServiceInjector
    }

}

/** Past the stuck-send wait by this much on the second look, so a send cut off just before start is old enough by then. */
private const val STUCK_SEND_RECHECK_SLACK_MS = 30_000L

/** How long after start the Deleted folder is swept, so Signal has had time to connect. */
private const val DELETED_SWEEP_DELAY_MS = 2 * 60_000L
