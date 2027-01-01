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
package com.wanderwildwood.kotozute.feature.settings

import android.Manifest
import android.animation.ObjectAnimator
import android.content.pm.PackageManager
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.text.format.DateFormat
import androidx.core.content.ContextCompat
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.widget.Toast
import com.wanderwildwood.kotozute.common.DarkMode
import com.wanderwildwood.kotozute.feature.extensions.isEmojiOnly
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.bluelinelabs.conductor.RouterTransaction
import timber.log.Timber
import com.google.android.material.snackbar.Snackbar
import com.jakewharton.rxbinding2.view.clicks
import com.jakewharton.rxbinding2.view.longClicks
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDisposable
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.MenuItem
import com.wanderwildwood.kotozute.common.QkChangeHandler
import com.wanderwildwood.kotozute.common.QkDialog
import com.wanderwildwood.kotozute.common.base.QkController
import com.wanderwildwood.kotozute.common.util.Colors
import com.wanderwildwood.kotozute.common.util.TextViewStyler
import com.wanderwildwood.kotozute.common.util.armedWatch
import com.wanderwildwood.kotozute.common.util.extensions.animateLayoutChanges
import com.wanderwildwood.kotozute.common.util.extensions.setBackgroundTint
import com.wanderwildwood.kotozute.common.util.extensions.setVisible
import com.wanderwildwood.kotozute.common.widget.PreferenceView
import com.wanderwildwood.kotozute.common.widget.TextInputDialog
import com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncService
import com.wanderwildwood.kotozute.feature.settings.about.AboutDialog
import com.wanderwildwood.kotozute.feature.settings.autodelete.AutoDeleteDialog
import com.wanderwildwood.kotozute.feature.settings.swipe.SwipeActionsController
import com.wanderwildwood.kotozute.injection.appComponent
import com.wanderwildwood.kotozute.repository.SyncRepository
import com.wanderwildwood.kotozute.util.Preferences
import io.reactivex.Observable
import android.view.ViewGroup
import androidx.core.view.isVisible
import io.reactivex.subjects.PublishSubject
import io.reactivex.subjects.Subject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.coroutines.resume
import com.wanderwildwood.kotozute.databinding.SettingsControllerBinding
import com.wanderwildwood.kotozute.common.util.einkDialog

private const val PICK_EXPORT_FOLDER = 4803
private const val PICK_BACKUP_FOLDER = 4804

class SettingsController : QkController<SettingsView, SettingsState, SettingsPresenter>(), SettingsView {

    // ⚠ Bound once per view, not on every read. This was `get() = bind(containerView!!)`, and
    // render() reads `binding` over a hundred times, so each render walked the whole settings
    // tree a hundred times. A burst of Signal connection changes (right after the passphrase
    // lock opens, when the queued messages arrive) froze the screen into an ANR (2026-11-19).
    private var boundView: android.view.View? = null
    private var bound: SettingsControllerBinding? = null
    private val binding: SettingsControllerBinding
        get() {
            val view = containerView!!
            if (bound == null || boundView !== view) {
                bound = SettingsControllerBinding.bind(view)
                boundView = view
            }
            return bound!!
        }

    @Inject lateinit var context: Context
    @Inject lateinit var colors: Colors
    @Inject lateinit var textSizeDialog: QkDialog
    @Inject lateinit var sendDelayDialog: QkDialog
    @Inject lateinit var groupMessagesDialog: QkDialog
    @Inject lateinit var mmsSizeDialog: QkDialog
    @Inject lateinit var photoQualityDialog: QkDialog
    @Inject lateinit var messageLinkHandlingDialog: QkDialog

    @Inject override lateinit var presenter: SettingsPresenter

    private val signatureDialog: TextInputDialog by lazy {
        TextInputDialog(activity!!, context.getString(R.string.settings_signature_title), signatureSubject::onNext)
    }
    private val autoDeleteDialog: AutoDeleteDialog by lazy {
        AutoDeleteDialog(activity!!, autoDeleteSubject::onNext)
    }
    private val aboutDialog: AboutDialog by lazy {
        AboutDialog(activity!!) { aboutLongClickSubject.onNext(Unit) }
    }

    private val signatureSubject: Subject<String> = PublishSubject.create()
    private val autoDeleteSubject: Subject<Int> = PublishSubject.create()
    private val desktopSyncResetSubject: Subject<Unit> = PublishSubject.create()
    private val desktopSyncForgetSubject: Subject<String> = PublishSubject.create()
    private val desktopSyncTlsSubject: Subject<Boolean> = PublishSubject.create()

    /**
     * The network can change under an open page and nothing tells this screen, so the address
     * is looked at again every few seconds. It is redrawn only when it differs.
     */
    private val addressTick: Runnable = object : Runnable {
        override fun run() {
            showDesktopSyncAddress()
            binding.desktopSyncAddress.postDelayed(this, 3000)
        }
    }
    private val signalExportFolderSubject: Subject<String> = PublishSubject.create()
    private val signalBackupFolderSubject: Subject<String> = PublishSubject.create()
    private val signalBackupKeySubject: Subject<Pair<String, String>> = PublishSubject.create()

    /**
     * A result that arrives while nobody is listening.
     *
     * The intents the presenter subscribes to are bound in onAttach and torn down when this
     * screen stops -- which is exactly what opening a picker or a scanner does to it. The
     * result then comes back before the screen is attached again, so a value handed straight
     * to its subject is handed to nothing: the folder was chosen, and no import ran. Held
     * here instead, and given up once there is somebody to give it to.
     */
    private var pendingExportFolder: String? = null
    private var pendingImportResult:
        Pair<com.wanderwildwood.kotozute.repository.SignalRepository.ImportStats?, Throwable?>? = null
    private var pendingBackupFolder: String? = null
    private val signalUnpairSubject: Subject<Unit> = PublishSubject.create()
    private val signalBecomeMainSubject: Subject<Unit> = PublishSubject.create()

    /** The account's own name, as two parts. See [askSignalProfileName]. */
    private val signalProfileNameSubject: Subject<Pair<String, String>> = PublishSubject.create()
    private val signalProxyAddressSubject: Subject<Pair<String, Int>> = PublishSubject.create()
    private val signalFetchContactsSubject: Subject<Unit> = PublishSubject.create()

    private val signalDiscoverContactsSubject: Subject<Unit> = PublishSubject.create()
    private val aboutLongClickSubject: Subject<Unit> = PublishSubject.create()


    init {
        appComponent.inject(this)
        retainViewMode = RetainViewMode.RETAIN_DETACH
        layoutRes = R.layout.settings_controller
        setHasOptionsMenu(true)

        colors.themeObservable()
                .autoDisposable(scope())
                .subscribe { activity?.recreate() }
    }

    override fun onViewCreated() {
        binding.preferences.postDelayed({ binding.preferences?.animateLayoutChanges = true }, 100)
        tightenDesktopRows()
        textSizeDialog.adapter.setData(R.array.text_sizes)
        sendDelayDialog.adapter.setData(R.array.delayed_sending_labels)
        groupMessagesDialog.adapter.setData(R.array.group_messages_labels)
        mmsSizeDialog.adapter.setData(R.array.mms_sizes, R.array.mms_sizes_ids)
        photoQualityDialog.adapter.setData(R.array.photo_qualities)
        messageLinkHandlingDialog.adapter.setData(R.array.messageLinkHandlings, R.array.messageLinkHandling_ids)

        // The setup guide hides its DuraSpeed page by the same check, so the two always agree.
        val context = binding.preferences.context
        if (com.wanderwildwood.kotozute.feature.main.DuraSpeed.isKompakt(context)) {
            binding.signalKeepConnected.summary = context.getString(R.string.settings_signal_keep_summary) +
                " " + context.getString(R.string.settings_signal_keep_duraspeed)
        }
    }

    /** Desktop Sync's rows sit closer than the others', so the page fits without scrolling. */
    private fun tightenDesktopRows() {
        val section = binding.sectionDesktop
        val density = section.resources.displayMetrics.density
        val pad = (8 * density).toInt()
        for (i in 0 until section.childCount) {
            val row = section.getChildAt(i) as? PreferenceView ?: continue
            row.minimumHeight = (48 * density).toInt()
            row.findViewById<View>(R.id.textColumn).updatePadding(top = pad, bottom = pad)
        }
    }

    override fun onDetach(view: View) {
        // Leaving this screen for another one in the same activity is not a pause, so the
        // watch would not see it: an armed row must not be waiting when the screen comes back.
        if (resetArmed || unpairArmed || setAsideArmed || unreadableArmed) activity?.armedWatch()?.disarm()
        binding.desktopSyncAddress.removeCallbacks(addressTick)
        super.onDetach(view)
    }

    override fun onAttach(view: View) {
        super.onAttach(view)
        presenter.bindIntents(this)
        showSetAside()
        showAttachmentsLocked()
        binding.desktopSyncAddress.post(addressTick)
        // After the intents are bound, never before: these are the results that came back
        // while this screen was stopped.
        pendingExportFolder?.let { folder ->
            pendingExportFolder = null
            signalExportFolderSubject.onNext(folder)
        }
        pendingBackupFolder?.let { folder ->
            pendingBackupFolder = null
            signalBackupFolderSubject.onNext(folder)
        }
        // An import that finished while this screen was away still has to say so.
        pendingImportResult?.let { (stats, failure) ->
            pendingImportResult = null
            showSignalImportResult(stats, failure)
        }
        // the view is retained across detach, so restore whichever section was open
        setTitle(openTitle)
        showBackButton(true)
        openAtLockScreenOnce()
    }

    /** Opened from Glance's door: Back from the section it opened goes back there. */
    private var cameForLockScreen = false
    private var lockScreenEntryHandled = false

    /**
     * Glance's door ([ACTION_LOCK_SCREEN_SETTING]) opens the section holding "Unread on the
     * lock screen", turned to the page that row is on. Only the action is read.
     */
    private fun openAtLockScreenOnce() {
        if (lockScreenEntryHandled) return
        lockScreenEntryHandled = true
        if (activity?.intent?.action != ACTION_LOCK_SCREEN_SETTING) return
        showSection(R.id.sectionDisplay, R.string.settings_category_general)
        cameForLockScreen = true
        val scroll = binding.contentView
        scroll.post {
            val row = containerView?.findViewById<View>(R.id.lockScreen) ?: return@post
            var top = 0
            var v: View = row
            while (v !== scroll) {
                top += v.top
                v = v.parent as? View ?: return@post
            }
            // Only when the row is below the first page; it then heads its page, on a row edge.
            if (top + row.height > scroll.height - scroll.paddingTop) scroll.scrollTo(0, top)
        }
    }

    /**
     * The rows now live inside per-section containers rather than directly under [preferences],
     * so this walks the tree instead of only the immediate children.
     */
    private fun collectPreferences(group: ViewGroup): List<PreferenceView> =
            (0 until group.childCount)
                    .map { index -> group.getChildAt(index) }
                    .flatMap { child ->
                        when (child) {
                            is PreferenceView -> listOf(child)
                            is ViewGroup -> collectPreferences(child)
                            else -> emptyList()
                        }
                    }

    override fun preferenceClicks(): Observable<PreferenceView> = collectPreferences(binding.preferences)
            .map { preference -> preference.clicks().map { preference } }
            .let { preferences -> Observable.merge(preferences) }

    private var openSection: Int = 0
    private var openTitle: Int = R.string.title_settings

    /**
     * Sections are swapped in place rather than pushed as separate controllers: every row still
     * exists in one layout, so the presenter's render() keeps working untouched. It also avoids a
     * push animation, which this app deliberately does not want on e-ink.
     */
    override fun showSection(container: Int, title: Int) {
        cameForLockScreen = false
        openSection = container
        openTitle = title
        // Sections swap in place, so this controller outlives any one of them and the
        sectionContainers().forEach { section -> section.isVisible = section.id == container }
        // Every section opens at its first page. The scroll view is shared, so without this a
        // section opened from the main list's second page began part way down, on a cut row.
        binding.contentView.scrollTo(0, 0)
        showDesktopSyncAddress()
        setTitle(title)
        setAboutVisible(themedActivity?.toolbar?.menu)
    }

    private fun sectionContainers() = listOf(
            binding.sectionRoot, binding.sectionDisplay,
            binding.sectionSending, binding.sectionPrivacy, binding.sectionStorage,
            binding.sectionDesktop, binding.sectionSignal, binding.sectionHelp)

    /**
     * A heading shows only while a row under it does (STYLE.md: no heading over an empty
     * group). Rows come and go with the account's state -- most of the Signal page is hidden
     * until a phone is linked -- so this runs after every render rather than once.
     */
    private fun syncHeadings() {
        sectionContainers().forEach { section ->
            var heading: View? = null
            var anyVisible = false
            for (i in 0 until section.childCount) {
                val child = section.getChildAt(i)
                if (child.tag == HEADING_TAG) {
                    heading?.isVisible = anyVisible
                    heading = child
                    anyVisible = false
                } else if (child is PreferenceView && child.isVisible) {
                    anyVisible = true
                }
            }
            heading?.isVisible = anyVisible
        }
    }

    override fun handleBack(): Boolean {
        // Back with a row armed only disarms it; the next Back leaves (STYLE.md).
        if (resetArmed || unpairArmed || setAsideArmed || unreadableArmed) {
            activity?.armedWatch()?.disarm()
            return true
        }
        if (cameForLockScreen) return super.handleBack()
        if (openSection != 0 && openSection != binding.sectionRoot.id) {
            showSection(binding.sectionRoot.id, R.string.title_settings)
            return true
        }
        return super.handleBack()
    }

    override fun aboutLongClicks(): Observable<*> = aboutLongClickSubject

    override fun desktopSyncResetConfirmed(): Observable<*> = desktopSyncResetSubject

    override fun desktopSyncForgetConfirmed(): Observable<String> = desktopSyncForgetSubject

    override fun desktopSyncTlsConfirmed(): Observable<Boolean> = desktopSyncTlsSubject

    override fun signalExportFolderChosen(): Observable<String> = signalExportFolderSubject

    override fun signalBackupFolderChosen(): Observable<String> = signalBackupFolderSubject

    override fun signalBackupKeyEntered(): Observable<Pair<String, String>> = signalBackupKeySubject

    override fun signalUnpairConfirmed(): Observable<*> = signalUnpairSubject
    override fun signalBecomeMainConfirmed(): Observable<*> = signalBecomeMainSubject

    override fun signalProfileNameEntered(): Observable<Pair<String, String>> = signalProfileNameSubject
    override fun signalProxyAddressEntered(): Observable<Pair<String, Int>> = signalProxyAddressSubject

    override fun signalFetchContactsConfirmed(): Observable<*> = signalFetchContactsSubject

    override fun signalDiscoverContactsConfirmed(): Observable<*> = signalDiscoverContactsSubject

    /**
     * Whether the reset row is armed, and the callback that stands it back down. The
     * activity's [com.wanderwildwood.kotozute.common.util.ArmedWatch] calls it: no timer, the
     * next other touch, Back or leaving disarms.
     */
    private var resetArmed = false
    private val disarmRunnable: () -> Unit = { disarmReset() }

    private var unpairArmed = false
    private val disarmUnpairRunnable: () -> Unit = { disarmUnpair() }

    /**
     * How many Signal attachments can never be opened again, their key being gone for good;
     * 0 while the key only refuses for now, when the row has nothing to press.
     */
    private var unreadableCount = 0
    private var unreadableArmed = false
    private val disarmUnreadableRunnable: () -> Unit = { disarmUnreadable() }

    /**
     * The line that says Signal attachments cannot be opened, shown only while that is so.
     * It says what happened and what may help. When the key is gone for good, it says so
     * and offers to remove what can never be opened, so new attachments can be kept. Asked
     * off the main thread, because the answer comes from the phone's keystore.
     */
    private fun showAttachmentsLocked() {
        kotlin.concurrent.thread(isDaemon = true) {
            val locked = runCatching { signalRepo.attachmentsLocked() }.getOrDefault(false)
            val unreadable = if (locked) runCatching { signalRepo.unreadableAttachmentCount() }.getOrDefault(0) else 0
            activity?.runOnUiThread {
                if (!isAttached) return@runOnUiThread
                val context = activity ?: return@runOnUiThread
                unreadableCount = unreadable
                binding.attachmentsLocked.setVisible(locked)
                if (unreadableArmed) return@runOnUiThread
                if (unreadable > 0) {
                    binding.attachmentsLocked.title = context.getString(R.string.settings_attachments_lost_title)
                    binding.attachmentsLocked.summary = context.resources.getQuantityString(
                        R.plurals.settings_attachments_lost_summary, unreadable, unreadable
                    )
                } else {
                    binding.attachmentsLocked.title = context.getString(R.string.settings_attachments_locked_title)
                    binding.attachmentsLocked.summary = context.getString(R.string.settings_attachments_locked_summary)
                }
            }
        }
    }

    private fun disarmUnreadable() {
        unreadableArmed = false
        activity?.armedWatch()?.done(disarmUnreadableRunnable)
        showAttachmentsLocked()
    }

    /**
     * Arm-and-confirm, as the other rows that destroy something are. Only when the key is
     * gone for good; while it only refuses for now there is nothing to press.
     */
    override fun askRemoveUnreadableAttachments() {
        val context = activity ?: return
        if (unreadableCount <= 0) return
        if (unreadableArmed) {
            unreadableArmed = false
            context.armedWatch()?.done(disarmUnreadableRunnable)
            val appContext = context.applicationContext
            kotlin.concurrent.thread(isDaemon = true) {
                val removed = runCatching { signalRepo.removeUnreadableAttachments() }.getOrDefault(false)
                activity?.runOnUiThread {
                    Toast.makeText(
                        appContext,
                        if (removed) R.string.settings_attachments_lost_removed
                        else R.string.settings_attachments_lost_failed,
                        Toast.LENGTH_LONG
                    ).show()
                    if (isAttached) showAttachmentsLocked()
                }
            }
            return
        }
        unreadableArmed = true
        binding.attachmentsLocked.title = context.getString(R.string.settings_set_aside_armed)
        binding.attachmentsLocked.summary = context.resources.getQuantityString(
            R.plurals.settings_attachments_lost_armed_summary, unreadableCount, unreadableCount
        )
        context.armedWatch()?.arm(disarmUnreadableRunnable)
    }

    private var setAsideArmed = false
    private val disarmSetAsideRunnable: () -> Unit = { disarmSetAside() }

    private fun disarmSetAside() {
        setAsideArmed = false
        activity?.armedWatch()?.done(disarmSetAsideRunnable)
        showSetAside()
    }

    /**
     * The row for message files that were set aside because they would not open. Shown only
     * when there are any, with how many and how much room they take.
     */
    private fun showSetAside() {
        val context = activity ?: return
        val found = com.wanderwildwood.kotozute.common.util.SetAsideDatabases.find(context)
        binding.setAsideDatabases.setVisible(found.count > 0)
        if (found.count == 0) return
        binding.setAsideDatabases.title = context.getString(R.string.settings_set_aside_title)
        binding.setAsideDatabases.summary = context.resources.getQuantityString(
            R.plurals.settings_set_aside_summary,
            found.count,
            found.count,
            android.text.format.Formatter.formatShortFileSize(context, found.bytes)
        )
    }

    /** Arm-and-confirm, as the other rows that destroy something are. */
    override fun askRemoveSetAside() {
        val context = activity ?: return
        if (setAsideArmed) {
            com.wanderwildwood.kotozute.common.util.SetAsideDatabases.remove(context)
            disarmSetAside()
            return
        }
        setAsideArmed = true
        binding.setAsideDatabases.title = context.getString(R.string.settings_set_aside_armed)
        binding.setAsideDatabases.summary = context.getString(R.string.settings_set_aside_armed_summary)
        context.armedWatch()?.arm(disarmSetAsideRunnable)
    }

    private fun disarmUnpair() {
        unpairArmed = false
        activity?.armedWatch()?.done(disarmUnpairRunnable)
        binding.signalUnpair.title = activity?.getString(R.string.settings_signal_unpair_title).orEmpty()
        binding.signalUnpair.summary = activity?.getString(R.string.settings_signal_unpair_summary)
    }

    private fun disarmReset() {
        resetArmed = false
        activity?.armedWatch()?.done(disarmRunnable)
        binding.desktopSyncReset.title = activity?.getString(R.string.settings_desktop_sync_reset_title).orEmpty()
        binding.desktopSyncReset.summary = null
    }





    override fun textSizeSelected(): Observable<Int> = textSizeDialog.adapter.menuItemClicks

    override fun sendDelaySelected(): Observable<Int> = sendDelayDialog.adapter.menuItemClicks

    override fun groupMessagesSelected(): Observable<Int> = groupMessagesDialog.adapter.menuItemClicks

    override fun signatureChanged(): Observable<String> = signatureSubject

    override fun autoDeleteChanged(): Observable<Int> = autoDeleteSubject

    override fun mmsSizeSelected(): Observable<Int> = mmsSizeDialog.adapter.menuItemClicks

    override fun photoQualitySelected(): Observable<Int> = photoQualityDialog.adapter.menuItemClicks

    override fun messageLinkHandlingSelected(): Observable<Int> = messageLinkHandlingDialog.adapter.menuItemClicks

    override fun render(state: SettingsState) {




        binding.delayed.summary = state.sendDelaySummary
        sendDelayDialog.adapter.selectedItem = state.sendDelayId
        binding.groupMessages.summary = state.groupMessagesSummary
        groupMessagesDialog.adapter.selectedItem = state.groupMessagesId

        binding.delivery.checkbox.isChecked = state.deliveryEnabled
        binding.readReceipts.checkbox.isChecked = state.readReceiptsEnabled
        binding.desktopSync.summary = state.desktopSyncSummary
        binding.desktopSync.checkbox.isChecked = state.desktopSyncEnabled
        binding.desktopSyncLink.setVisible(state.desktopSyncEnabled)
        binding.desktopSyncTls.setVisible(state.desktopSyncEnabled)
        binding.desktopSyncTls.summary = context.getString(
            if (state.desktopSyncTls) R.string.settings_desktop_sync_summary_on
            else R.string.settings_desktop_sync_tls_off
        )
        showDesktopSyncAddress()
        binding.desktopSyncVpnOnly.setVisible(state.desktopSyncEnabled)
        binding.desktopSyncVpnOnly.checkbox.isChecked = state.desktopSyncVpnOnly
        // A paired browser can be forgotten, one or all, with the server off too.
        val browserRows = desktopSyncBrowserRowsShown(state.desktopSyncEnabled, state.desktopSyncBrowsersCount)
        binding.desktopSyncReset.setVisible(browserRows)
        binding.desktopSyncBrowsers.setVisible(browserRows)
        binding.desktopSyncBrowsers.summary = state.desktopSyncBrowsersSummary

        // Linking again is not additive -- it registers a new device and abandons the old
        // one's keys -- so a device that already has a link is told that before it taps.
        binding.signalLink.summary = context.getString(
            if (state.signalLinkedDirectly) R.string.settings_signal_link_relinked
            else R.string.settings_signal_link_summary
        )
        // Only while there is no Signal here yet. Once the phone has an account, this row
        // would be an offer to re-register -- which is the same destructive act again, with
        // nothing gained.
        binding.signalRegister.setVisible(!state.signalLinkedDirectly)
        // Primary only: a linked device inherits the primary's profile and must not write
        // over it. See [SettingsState.signalIsPrimary].
        binding.signalProfileName.setVisible(state.signalIsPrimary)
        binding.signalDevices.setVisible(state.signalIsPrimary)

        binding.signalEnabled.setVisible(state.signalPaired)
        binding.signalEnabled.checkbox.isChecked = state.signalEnabled
        binding.signalUnpair.setVisible(state.signalPaired)
        // The status line only means anything once Signal is actually switched on.
        binding.signalOpen.setVisible(state.signalPaired && state.signalEnabled)
        // Offered to any phone that is set up, not only one that was reaching Signal through
        // a bridge. Importing used to run on the bridge's machine, so these were of use only
        // to somebody who had one; they run here now, and a linked phone is exactly the case
        // that starts with no history and holds the only copy of what it has since been
        // given.
        val signalSetUp = (state.signalPaired || state.signalLinkedDirectly) && state.signalEnabled
        binding.signalFetchContacts.setVisible(signalSetUp)
        // Only a phone that is itself a device on the account. Anything else has no
        // credentials to ask the enclave with, and sending the address book off the phone to
        // be told so is the wrong way to find out.
        binding.signalDiscoverContacts.setVisible(state.signalLinkedDirectly && state.signalEnabled)
        binding.signalHistoryImport.setVisible(signalSetUp)
        binding.signalHistoryExport.setVisible(signalSetUp)
        binding.signalAccount.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalProxy.checkbox.isChecked = state.signalProxyEnabled
        // The one thing the switch cannot say for itself: what it turns off.
        binding.signalProxy.summary =
            if (state.signalProxyEnabled) context.getString(R.string.settings_signal_proxy_calls_off) else null
        binding.signalProxyAddress.summary = context.getString(
            R.string.settings_signal_proxy_address_summary, state.signalProxyHost, state.signalProxyPort
        )
        binding.signalGroupsOneByOne.setVisible(signalSetUp)
        binding.signalGroupsOneByOne.checkbox.isChecked = state.signalGroupsOneByOne
        binding.signalKeepConnected.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalKeepConnected.checkbox.isChecked = state.signalKeepConnected
        binding.signalWeave.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalWeave.checkbox.isChecked = state.signalWeave
        // Only with two lists to choose between.
        binding.signalOpensFirst.setVisible(
            state.signalPaired && state.signalEnabled && !state.signalWeave
        )
        binding.signalOpensFirst.checkbox.isChecked = state.signalOpensFirst
        // Only with one list, where the rails are mixed and a marker tells them apart.
        binding.markSmsRows.setVisible(
            state.signalPaired && state.signalEnabled && state.signalWeave
        )
        binding.markSmsRows.checkbox.isChecked = state.markSmsRows
        binding.askDefaultSms.checkbox.isChecked = state.askDefaultSms
        binding.signalReceipts.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalReceipts.checkbox.isChecked = state.signalReadReceipts
        binding.signalTyping.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalAbout.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalUsername.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalNumberPrivacy.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalTyping.checkbox.isChecked = state.signalTypingIndicators
        // Only while it is true. Switched off in Android's settings, not here, so the app is
        // the one place that can say so.
        binding.signalNotificationsOff.setVisible(
            state.signalPaired && state.signalEnabled &&
                com.wanderwildwood.kotozute.feature.signal.NotificationsOff.any(binding.root.context)
        )
        // Only on Android 14 and later, and only while calls cannot wake the screen.
        binding.signalFullScreenCalls.setVisible(
            state.signalPaired && state.signalEnabled &&
                !com.wanderwildwood.kotozute.feature.signal.FullScreenCalls.isAllowed(binding.root.context)
        )
        // Only while it is needed: once Android lets Messaging run, there is nothing to ask.
        binding.signalBackground.setVisible(
            state.signalPaired && state.signalEnabled &&
                !com.wanderwildwood.kotozute.feature.signal.BackgroundRunning.isAllowed(binding.root.context)
        )
        binding.signalStatus.setVisible(state.signalPaired && state.signalEnabled)
        binding.signalStatus.summary = state.signalStatusSummary

        binding.unreadAtTop.checkbox.isChecked = state.unreadAtTopEnabled
        binding.keepMutedArchived.checkbox.isChecked = state.keepMutedArchived
        binding.allOnlyPeople.checkbox.isChecked = state.allOnlyPeopleEnabled
        // Without tabs there is no first tab to choose for.
        binding.allOnlyPeople.setVisible(!state.hideTabs)
        binding.hideTabs.checkbox.isChecked = state.hideTabs
        binding.silenceUnknownSenders.checkbox.isChecked = state.silenceUnknownSenders
        binding.silenceUnknownSenders.summary = context.getString(
            if (state.hideTabs) R.string.settings_silence_unknown_summary_no_tabs
            else R.string.settings_silence_unknown_summary
        )
        binding.keepDeleted.checkbox.isChecked = state.keepDeleted
        binding.deleted.setVisible(state.keepDeleted || state.deletedHasAny)
        binding.darkMode.setVisible(DarkMode.ownSwitch(context))
        binding.darkMode.checkbox.isChecked = state.darkMode
        binding.lockScreen.checkbox.isChecked = state.lockScreenEnabled
        // Shown when Glance is installed, or when somebody set the switch on (so it can still be
        // turned off). The switch starts on, and that alone is no reason for a row without Glance.
        val glanceHere = runCatching {
            context.packageManager.getPackageInfo(com.wanderwildwood.kotozute.glance.GlanceProvider.READER, 0)
        }.isSuccess
        val lockScreenChosen = android.preference.PreferenceManager.getDefaultSharedPreferences(context).contains("lockScreen")
        binding.lockScreen.setVisible(glanceHere || (lockScreenChosen && state.lockScreenEnabled))

        binding.signature.summary = state.signature.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.settings_signature_summary)
        // The switch is there once there is a signature to switch.
        binding.signatureEnabled.setVisible(state.signature.isNotBlank())
        binding.signatureEnabled.checkbox.isChecked = state.signatureEnabled

        binding.textSize.setVisible(!DarkMode.phoneDecides(context))
        binding.textSize.summary = state.textSizeSummary
        textSizeDialog.adapter.selectedItem = state.textSizeId




        binding.unicode.checkbox.isChecked = state.stripUnicodeEnabled
        binding.mobileOnly.checkbox.isChecked = state.mobileOnly

        binding.autoDelete.summary = when (state.autoDelete) {
            0 -> context.getString(R.string.settings_auto_delete_never)
            else -> context.resources.getQuantityString(
                    R.plurals.settings_auto_delete_summary, state.autoDelete, state.autoDelete)
        }

        binding.longAsMms.checkbox.isChecked = state.longAsMms

        binding.mmsSize.summary = state.maxMmsSizeSummary
        binding.filePicker.summary = filePickerLabel()
        // Only when another app can hand over files; Android's own picker alone is nothing to choose.
        binding.filePicker.setVisible(com.wanderwildwood.kotozute.common.util.FilePicker.others(context).isNotEmpty())
        mmsSizeDialog.adapter.selectedItem = state.maxMmsSizeId
        binding.photoQuality.setVisible(state.signalPaired && state.signalEnabled)
        binding.photoQuality.summary = state.photoQualitySummary
        photoQualityDialog.adapter.selectedItem = state.photoQualityId

        binding.messageLinkHandling.summary = state.messageLinkHandlingSummary
        messageLinkHandlingDialog.adapter.selectedItem = state.messageLinkHandlingId

        binding.disableScreenshots.checkbox.isChecked = state.disableScreenshotsEnabled

        // The Sync row says how far it has got, in the place a row shows its value. There was a
        // bar under it that slid towards the same number -- motion an e-ink panel pays for in
        // full redraws, to say what the count says exactly.
        binding.sync.summary = when (state.syncProgress) {
            is SyncRepository.SyncProgress.Idle -> activity?.getString(R.string.settings_sync_summary)
            is SyncRepository.SyncProgress.Running -> when {
                state.syncProgress.indeterminate || state.syncProgress.max <= 0 ->
                    activity?.getString(R.string.settings_syncing)
                else -> activity?.getString(
                    R.string.settings_syncing_count,
                    state.syncProgress.progress, state.syncProgress.max
                )
            }
        }

        syncHeadings()
    }

    override fun showTextSizePicker() = textSizeDialog.show(activity!!)

    override fun showDelayDurationDialog() = sendDelayDialog.show(activity!!)

    override fun showGroupMessagesDialog() = groupMessagesDialog.show(activity!!)

    override fun showSignatureDialog(signature: String) = signatureDialog.setText(signature).show()

    @Inject lateinit var signalRepo: com.wanderwildwood.kotozute.repository.SignalRepository

    /**
     * This account's About, as Signal shows it under a name. A leading emoji, if typed, is
     * the status emoji Signal keeps beside it. Saving writes the whole profile back as it
     * stands, with only this changed; see `SignalProfiles.setOwnAbout`.
     */
    override fun showSignalAboutDialog() {
        val activity = activity ?: return
        TextInputDialog(activity, context.getString(R.string.settings_signal_about_hint)) { text ->
            val trimmed = text.trim()
            val first = trimmed.substringBefore(' ')
            val (emoji, about) = if (first.isNotEmpty() && first.isEmojiOnly()) {
                first to trimmed.substringAfter(' ', "").trim()
            } else {
                "" to trimmed
            }
            kotlin.concurrent.thread(isDaemon = true) {
                val failure = signalRepo.setOwnAbout(about, emoji)
                activity.runOnUiThread {
                    Toast.makeText(
                        activity,
                        if (failure == null) activity.getString(R.string.settings_signal_about_saved)
                        else activity.getString(R.string.settings_signal_about_failed, failure.toString()),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.show()
    }

    /**
     * This account's username: upstream's `UsernameEditFragment`, with the number left to
     * Signal. Empty -- the dialog's Delete -- gives it up.
     */
    override fun showSignalUsernameDialog() {
        val activity = activity ?: return
        kotlin.concurrent.thread(isDaemon = true) {
            val current = signalRepo.privacy()?.username
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                TextInputDialog(activity, activity.getString(R.string.settings_signal_username_hint)) { text ->
                    val wanted = text.trim()
                    kotlin.concurrent.thread(isDaemon = true) {
                        val message = if (wanted.isEmpty()) {
                            if (signalRepo.deleteUsername()) activity.getString(R.string.settings_signal_username_removed)
                            else activity.getString(R.string.settings_signal_username_failed, "")
                        } else when (val r = signalRepo.setUsername(wanted)) {
                            is com.wanderwildwood.kotozute.repository.SignalRepository.UsernameOutcome.Set -> activity.getString(R.string.settings_signal_username_set, r.username)
                            com.wanderwildwood.kotozute.repository.SignalRepository.UsernameOutcome.Taken -> activity.getString(R.string.settings_signal_username_taken)
                            com.wanderwildwood.kotozute.repository.SignalRepository.UsernameOutcome.Invalid -> activity.getString(R.string.settings_signal_username_invalid)
                            is com.wanderwildwood.kotozute.repository.SignalRepository.UsernameOutcome.Failed -> activity.getString(R.string.settings_signal_username_failed, r.why)
                        }
                        activity.runOnUiThread { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }
                    }
                }.setText(current.orEmpty()).apply {
                    setTitle(current?.let { activity.getString(R.string.settings_signal_username_current, it) }
                        ?: activity.getString(R.string.settings_signal_username_title))
                }.show()
            }
        }
    }

    /**
     * Upstream's phone-number privacy screen, as one choice of three: its two questions,
     * with "everybody sees it" meaning findable as upstream has it.
     */
    override fun showSignalNumberPrivacyDialog() {
        val activity = activity ?: return
        kotlin.concurrent.thread(isDaemon = true) {
            val now = signalRepo.privacy()
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (now == null) {
                    Toast.makeText(activity, R.string.signal_account_unreachable, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val checked = when {
                    now.everybodySeesNumber -> 0
                    now.findableByNumber -> 1
                    else -> 2
                }
                activity.einkDialog()
                    .setTitle(R.string.settings_signal_number_title)
                    .setSingleChoiceItems(
                        arrayOf(
                            activity.getString(R.string.settings_signal_number_everybody),
                            activity.getString(R.string.settings_signal_number_findable),
                            activity.getString(R.string.settings_signal_number_hidden)
                        ),
                        checked
                    ) { dialog, which ->
                        dialog.dismiss()
                        if (which == checked) return@setSingleChoiceItems
                        kotlin.concurrent.thread(isDaemon = true) {
                            val ok = signalRepo.setNumberPrivacy(everybodySees = which == 0, findable = which != 2)
                            activity.runOnUiThread {
                                Toast.makeText(
                                    activity,
                                    if (ok) R.string.settings_signal_number_saved else R.string.settings_signal_number_failed,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton(R.string.button_cancel, null)
                    .show()
            }
        }
    }

    @Inject lateinit var filePrefs: com.wanderwildwood.kotozute.util.Preferences

    /** What the attach buttons ask for files: the chosen app's name, or Android's own. */
    private fun filePickerLabel(): String {
        val pkg = filePrefs.filePicker.get()
        return com.wanderwildwood.kotozute.common.util.FilePicker.choices(context)
            .firstOrNull { it.packageName == pkg }?.label
            ?: context.getString(R.string.settings_file_picker_system)
    }

    /**
     * Which app every attach button asks for files. Android offers no "always" for this --
     * its own picker outranks the rest -- so it is chosen here. See `FilePicker`.
     */
    override fun showFilePickerDialog() {
        val activity = activity ?: return
        com.wanderwildwood.kotozute.common.util.FilePicker.choose(activity, filePrefs) {
            binding.filePicker.summary = filePickerLabel()
        }
    }

    override fun showAutoDeleteDialog(days: Int) = autoDeleteDialog.setExpiry(days).show()

    override suspend fun showAutoDeleteWarningDialog(messages: Int): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            activity!!.einkDialog()
                    .setTitle(R.string.settings_auto_delete_warning)
                    .setMessage(context.resources.getString(R.string.settings_auto_delete_warning_message, messages))
                    .setOnCancelListener { cont.resume(false) }
                    .setNegativeButton(R.string.button_cancel) { _, _ -> cont.resume(false) }
                    .setPositiveButton(R.string.button_yes) { _, _ -> cont.resume(true) }
                    .show()
        }
    }

    override fun showMmsSizePicker() = mmsSizeDialog.show(activity!!)

    override fun showPhotoQualityPicker() = photoQualityDialog.show(activity!!)

    override fun showMessageLinkHandlingDialogPicker() = messageLinkHandlingDialog.show(activity!!)

    override fun chooseSignalExportFolder() {
        // A folder, not a file: an export is main.jsonl beside the pictures it names, and
        // picking the file alone would import a history with every attachment missing.
        val intent = com.wanderwildwood.kotozute.common.util.FilesPicker.aim(
            activity ?: return, android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE))
        startActivityForResult(intent, PICK_EXPORT_FOLDER)
    }

    override fun chooseSignalBackupFolder() {
        val intent = com.wanderwildwood.kotozute.common.util.FilesPicker.aim(
            activity ?: return, android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE))
        startActivityForResult(intent, PICK_BACKUP_FOLDER)
    }

    override fun askSignalBackupKey(folder: String) {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            val input = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(activity).apply {
                setHint(R.string.settings_signal_backup_key_hint)
                // Digits and the spaces they were written down in. A phone keyboard that
                // opens on letters for a key that has none is a small cruelty.
                inputType = android.text.InputType.TYPE_CLASS_PHONE
                setSingleLine(true)
            }
            activity.einkDialog()
                .setTitle(R.string.settings_signal_backup_key_title)
                .setMessage(R.string.settings_signal_backup_key_body)
                .setView(input)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    signalBackupKeySubject.onNext(folder to input.text.toString())
                }
                .show()
        }
    }

    override fun showSignalBackupKeyWrong(folder: String) {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            binding.signalHistoryImport.summary =
                activity.getString(R.string.settings_signal_import_summary)
            activity.einkDialog()
                .setTitle(R.string.settings_signal_backup_key_title)
                .setMessage(R.string.settings_signal_backup_key_wrong)
                .setNegativeButton(R.string.button_cancel, null)
                // The likeliest reason to be here is a digit typed wrong, so the way back is
                // the same dialog rather than the whole journey through the picker again.
                .setPositiveButton(R.string.settings_signal_backup_key_again) { _, _ ->
                    askSignalBackupKey(folder)
                }
                .show()
        }
    }

    override fun showSignalExportProgress(messages: Int) {
        activity?.runOnUiThread {
            binding.signalHistoryExport.summary =
                activity?.getString(R.string.settings_signal_history_writing, messages)
        }
    }

    override fun showSignalExportResult(
        stats: com.wanderwildwood.kotozute.repository.SignalRepository.ExportStats?,
        failure: Throwable?
    ) {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            binding.signalHistoryExport.summary =
                activity.getString(R.string.settings_signal_export_summary)
            // ⚠ Named separately because they need different answers. "Choose a folder this
            // phone can write to" was shown for every failure, including the one that never
            // reached the folder -- which sent people to change the one thing that was fine.
            val message = if (stats == null) {
                when {
                    failure is com.wanderwildwood.kotozute.repository.AccountKeyNotSent &&
                        failure.asked ->
                        activity.getString(R.string.settings_signal_history_key_asked)
                    failure is com.wanderwildwood.kotozute.repository.AccountKeyNotSent ->
                        activity.getString(R.string.settings_signal_history_key_unanswered)
                    failure is com.wanderwildwood.kotozute.repository.AttachmentsLockedForExport ->
                        activity.getString(R.string.settings_signal_history_attachments_locked)
                    else -> activity.getString(R.string.settings_signal_history_not_written)
                }
            } else {
                buildString {
                    append(
                        activity.resources.getQuantityString(
                            R.plurals.settings_signal_history_written, stats.messages, stats.messages
                        )
                    )
                    append('\n').append(
                        activity.getString(R.string.settings_signal_history_written_where, stats.folder)
                    )
                    // Nothing to copy down for a copy locked to the account, which is every
                    // copy written now -- so the screen says what opens it instead of handing
                    // the reader thirty digits to look after.
                    append("\n\n").append(
                        if (stats.key.isBlank()) {
                            activity.getString(R.string.settings_signal_history_written_account)
                        } else {
                            activity.getString(
                                R.string.settings_signal_history_written_key, stats.key
                            )
                        }
                    )
                    if (stats.missing > 0) {
                        append('\n').append(
                            activity.resources.getQuantityString(
                                R.plurals.settings_signal_history_written_missing,
                                stats.missing, stats.missing
                            )
                        )
                    }
                }
            }
            val dialog = activity.einkDialog()
                .setTitle(R.string.settings_signal_history_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            // Selectable, because the thirty digits in it are the whole of what makes the
            // copy readable and copying them by hand is how they get written down wrong.
            dialog.findViewById<android.widget.TextView>(android.R.id.message)
                ?.setTextIsSelectable(true)
        }
    }

    /**
     * Asked every time, not once.
     *
     * This is the only thing in the app that sends the address book anywhere, and a row that
     * did it on a single tap would be a row somebody could press without knowing that. The
     * wording says where the numbers go and that Signal rations the asking; the quota is the
     * part that surprises people, because spending it affects the account rather than the app.
     */
    override fun askDiscoverContacts() {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            activity.einkDialog()
                .setTitle(R.string.settings_signal_discover_contacts_confirm_title)
                .setMessage(R.string.settings_signal_discover_contacts_confirm_body)
                .setPositiveButton(R.string.settings_signal_discover_contacts_confirm_yes) { _, _ ->
                    signalDiscoverContactsSubject.onNext(Unit)
                }
                .setNegativeButton(R.string.settings_signal_discover_contacts_confirm_no, null)
                .show()
        }
    }

    override fun showCrashLog(log: String) {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            val text = log.ifBlank { activity.getString(R.string.settings_crash_log_none) }
            activity.einkDialog()
                .setTitle(R.string.settings_crash_log_title)
                // ⚠ The text itself, not a summary of it. Whoever sends this is sending
                // whatever is on this screen, and a stack trace can carry message content in
                // an exception message -- so the screen is the disclosure, and there is no
                // path that sends anything they have not been shown.
                .setMessage(text)
                .setPositiveButton(R.string.settings_crash_log_send) { _, _ ->
                    if (log.isBlank()) return@setPositiveButton
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(
                            android.content.Intent.EXTRA_SUBJECT,
                            activity.getString(R.string.settings_crash_log_subject)
                        )
                        putExtra(android.content.Intent.EXTRA_TEXT, log)
                    }
                    // A chooser rather than a guess: this phone may have no mail app at all,
                    // and picking one for somebody is how a share ends in a crash of its own.
                    runCatching { activity.startActivity(android.content.Intent.createChooser(send, null)) }
                        .onFailure { Timber.w(it, "crash log: nothing on this phone would take it") }
                }
                .setNegativeButton(R.string.settings_crash_log_clear) { _, _ ->
                    com.wanderwildwood.kotozute.common.util.CrashLog.clear(activity)
                }
                .setNeutralButton(android.R.string.cancel, null)
                .show()
        }
    }

    override fun askFetchContacts() {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            activity.einkDialog()
                .setTitle(R.string.settings_signal_fetch_contacts_offer_title)
                .setMessage(R.string.settings_signal_fetch_contacts_offer_body)
                .setPositiveButton(R.string.settings_signal_fetch_contacts_offer_yes) { _, _ ->
                    signalFetchContactsSubject.onNext(Unit)
                }
                // Dismissible, and nothing breaks if it is dismissed. The row in this screen
                // does the same thing whenever they want it.
                .setNegativeButton(R.string.settings_signal_fetch_contacts_offer_no, null)
                .show()
        }
    }

    override fun showSignalFetchResult(what: String) {
        activity?.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            activity.einkDialog()
                .setTitle(R.string.settings_signal_fetch_contacts_title)
                .setMessage(what)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    /**
     * On the row rather than in a dialog. It is the only thing happening, the reader is
     * looking at the row they just tapped, and a dialog that cannot be dismissed while
     * thousands of messages are read is a locked screen with a number on it.
     */
    override fun showSignalImportProgress(messages: Int) {
        activity?.runOnUiThread {
            binding.signalHistoryImport.summary =
                activity?.getString(R.string.settings_signal_history_working, messages)
        }
    }

    override fun showSignalImportResult(
        stats: com.wanderwildwood.kotozute.repository.SignalRepository.ImportStats?,
        failure: Throwable?
    ) {
        // ⚠ Reading thousands of messages takes minutes, and the screen is not always still
        // there when it ends -- the panel blanks, or the reader goes to look at something
        // else. The result was then posted to a null activity and simply vanished: the row
        // had stopped counting and nothing ever said what came of it. Held instead, and
        // shown the next time this screen is open.
        val activity = activity ?: run {
            pendingImportResult = stats to failure
            return
        }
        activity.runOnUiThread {
            val activity = activity ?: return@runOnUiThread
            binding.signalHistoryImport.summary =
                activity.getString(R.string.settings_signal_import_summary)
            val message = if (stats == null) {
                // Two different things, and for a long time one sentence: a folder with no
                // export in it, and an export that could not be read. The second sent people
                // to re-pick a folder that was right all along.
                when (failure) {
                    null -> activity.getString(R.string.settings_signal_history_not_an_export)
                    else -> activity.getString(
                        R.string.settings_signal_history_unreadable,
                        failure.message ?: failure.javaClass.simpleName
                    )
                }
            } else {
                buildString {
                    append(activity.resources.getQuantityString(
                        R.plurals.settings_signal_history_imported, stats.messages, stats.messages
                    ))
                    if (stats.alreadyPresent > 0) {
                        append('\n').append(activity.getString(
                            R.string.settings_signal_history_already, stats.alreadyPresent
                        ))
                    }
                    // ⚠ The skipped rows are named, so the numbers add up. They were counted
                    // and never shown: a copy of 49 that reports 2 brought in and 43 already
                    // here leaves four unaccounted for, and from outside there is no way to
                    // tell four rows deliberately not carried from four rows lost. On the one
                    // screen whose whole job is to say a backup is complete, a total that does
                    // not reconcile is the same as no answer at all.
                    if (stats.skippedEvents > 0) {
                        append('\n').append(activity.resources.getQuantityString(
                            R.plurals.settings_signal_history_skipped_events,
                            stats.skippedEvents, stats.skippedEvents
                        ))
                    }
                    if (stats.skippedDeleted > 0) {
                        append('\n').append(activity.resources.getQuantityString(
                            R.plurals.settings_signal_history_skipped_deleted,
                            stats.skippedDeleted, stats.skippedDeleted
                        ))
                    }
                    if (stats.attachments > 0) {
                        append('\n').append(activity.resources.getQuantityString(
                            R.plurals.settings_signal_history_attachments,
                            stats.attachments, stats.attachments
                        ))
                    }
                    if (stats.attachmentsLost > 0) {
                        append('\n').append(activity.resources.getQuantityString(
                            R.plurals.settings_signal_history_attachments_lost,
                            stats.attachmentsLost, stats.attachmentsLost
                        ))
                    }
                    // A message the export could not attribute is the one silence worth
                    // breaking: on an account that knows itself this is always zero, so
                    // seeing it at all means something was lost rather than merely refused.
                    if (stats.skippedNoAuthor > 0) {
                        append('\n').append(
                            activity.resources.getQuantityString(
                                R.plurals.settings_signal_history_no_author,
                                stats.skippedNoAuthor, stats.skippedNoAuthor
                            )
                        )
                    }
                    // Only the skips a person can do something about. The rest -- events,
                    // tombstones, messages whose timer had already run out -- are things
                    // that were never going to be messages here, and listing them reads as
                    // loss where there was none.
                    if (stats.skippedUnknownGroup > 0) {
                        append('\n').append(activity.getString(
                            R.string.settings_signal_history_groups, stats.skippedUnknownGroup
                        ))
                    }
                }
            }
            activity.einkDialog()
                .setTitle(R.string.settings_signal_history_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    override fun showSignalAccountDialog(
        account: com.wanderwildwood.kotozute.repository.SignalAccount?
    ) {
        val activity = activity ?: return
        activity.runOnUiThread {
            val message = if (account == null) {
                activity.getString(R.string.signal_account_unreachable)
            } else {
                buildString {
                    append(account.number).append('\n')
                    if (account.selfUuid.isNotBlank()) append(account.selfUuid).append('\n')
                    append('\n')
                    append(activity.getString(R.string.signal_account_this_device_is, account.thisDeviceId))
                        .append("\n\n")
                    // Read-only: unlinking belongs to the primary, as in Signal itself.
                    if (account.devices.isEmpty()) {
                        append(activity.getString(R.string.signal_account_devices_unread)).append("\n\n")
                    } else {
                        append(activity.getString(R.string.signal_account_devices)).append('\n')
                        account.devices.forEach { d ->
                            val name = when {
                                d.name.isNotBlank() -> d.name
                                d.isPrimary -> activity.getString(R.string.signal_account_device_primary)
                                else -> activity.getString(R.string.signal_account_device_unnamed)
                            }
                            val seen = com.wanderwildwood.kotozute.feature.signal.lastSeenDay(activity, d.lastSeen)
                            append(activity.getString(R.string.signal_account_device_line, d.id, name, seen)).append('\n')
                        }
                        append(activity.getString(R.string.signal_account_unlink_note)).append("\n\n")
                    }
                    append(activity.getString(R.string.signal_account_linked_note))
                }
            }
            val builder = activity.einkDialog()
                .setTitle(R.string.settings_signal_account_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
            // Only on a linked phone that knows which device it is: a primary has nothing to
            // become, and 0 means the account could not be read well enough to act on.
            if (account != null && account.thisDeviceId > 1) {
                builder.setNeutralButton(R.string.signal_become_main) { _, _ -> askSignalBecomeMain() }
            }
            val dialog = builder.show()
            dialog.findViewById<android.widget.TextView>(android.R.id.message)
                ?.setTextIsSelectable(true)
        }
    }

    /** Says what it signs out before anything is sent; nothing happens without the second tap. */
    private fun askSignalBecomeMain() {
        val activity = activity ?: return
        activity.einkDialog()
            .setTitle(R.string.signal_become_main_title)
            .setMessage(R.string.signal_become_main_message)
            .setPositiveButton(R.string.signal_become_main_confirm) { _, _ -> signalBecomeMainSubject.onNext(Unit) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun showSignalBecomeMainResult(failure: String?) {
        // Called from the presenter's network thread, as the profile-name result is.
        activity?.runOnUiThread {
            val context = activity ?: return@runOnUiThread
            context.einkDialog()
                .setTitle(R.string.signal_become_main_title_done)
                .setMessage(
                    if (failure == null) context.getString(R.string.signal_become_main_done)
                    else context.getString(R.string.signal_become_main_failed, failure)
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    override fun showDesktopSyncLinkDialog(urls: List<Pair<String, String>>, hiddenByVpnOnly: Boolean) {
        if (urls.isEmpty()) {
            activity!!.einkDialog()
                .setTitle(R.string.settings_desktop_sync_link_title)
                .setMessage(
                    if (hiddenByVpnOnly) R.string.settings_desktop_sync_link_vpn_only
                    else R.string.settings_desktop_sync_link_none
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        // The address and a six-digit code: the only way in. A link with a token in it was
        // a secret sitting in history, bookmarks and the clipboard, so there is none now.
        val code = com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncPairing.issue()
        val hosts = urls

        // All of them, labelled. The relay listens on every interface, so on a phone with
        // both Wi-Fi and a VPN up there is more than one right answer and no way from
        // here to know which the computer can see. Showing one and hiding the rest is what
        // made a wrong address so hard to diagnose: the page just never loaded.
        // The code is replaced by a fresh one when it runs out or is used while this dialog is
        // open, with the time left counting down once a second; five wrong tries end it for
        // good until the dialog is opened again. The ticking only runs while the dialog shows.
        fun render(code: String?): String = buildString {
            append(activity!!.getString(R.string.settings_desktop_sync_code_intro)).append("\n\n")
            hosts.forEach { (label, url) -> append(label).append('\n').append(url).append("\n\n") }
            if (code != null) {
                append(activity!!.getString(
                    R.string.settings_desktop_sync_code,
                    code.substring(0, 3) + " " + code.substring(3)
                ))
                append("\n")
                append(activity!!.getString(
                    R.string.settings_desktop_sync_code_left,
                    com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncPairing.countdown(
                        com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncPairing.remainingMs()
                    )
                ))
            } else {
                append(activity!!.getString(R.string.settings_desktop_sync_code_locked))
            }
            append("\n\n")
            append(activity!!.getString(R.string.settings_desktop_sync_link_bookmark))
        }
        val message = render(code)
        val builder = activity!!.einkDialog()
                .setTitle(R.string.settings_desktop_sync_link_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)

        // With more than one address the copy button takes the first, which is the VPN
        // address when there is one; the rest are selectable in the dialog. The address
        // carries no token; the code is still typed.
        builder.setNeutralButton(R.string.settings_desktop_sync_link_copy) { _, _ ->
            val clipboard = activity!!
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Desktop Sync", urls.first().second))
            Toast.makeText(activity, R.string.settings_desktop_sync_link_copied, Toast.LENGTH_SHORT).show()
        }

        val dialog = builder.show()
        // Selectable as well as copyable, so part of it can be taken if that is what is wanted.
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.setTextIsSelectable(true)

        val pairing = com.wanderwildwood.kotozute.feature.desktopsync.DesktopSyncPairing
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var shown: String? = code
        val tick = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val current = pairing.show()?.code
                if (current != null || shown != null) {
                    shown = current
                    dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text = render(current)
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(tick, 1000)
        dialog.setOnDismissListener { handler.removeCallbacks(tick) }
    }

    /**
     * The row asks, not a dialog. One tap arms it and it says what a second tap will do; the
     * second tap does it. A dialog is two full-panel repaints to ask one question, and on
     * e-ink that is the expensive way to ask.
     *
     * It stays armed, with no timer, until the next other touch, Back or leaving the screen.
     */
    override fun askDesktopSyncReset() {
        if (resetArmed) {
            disarmReset()
            desktopSyncResetSubject.onNext(Unit)
            Toast.makeText(activity, R.string.settings_desktop_sync_reset_done, Toast.LENGTH_SHORT).show()
            return
        }
        resetArmed = true
        binding.desktopSyncReset.title = activity?.getString(R.string.settings_desktop_sync_reset_armed).orEmpty()
        binding.desktopSyncReset.summary = activity?.getString(R.string.settings_desktop_sync_reset_armed_summary)
        activity?.armedWatch()?.arm(disarmRunnable)
    }

    override fun askDesktopSyncTls(on: Boolean) {
        val activity = activity ?: return
        activity.einkDialog()
            .setTitle(R.string.settings_desktop_sync_tls_title)
            .setMessage(R.string.settings_desktop_sync_tls_summary)
            .setPositiveButton(
                if (on) R.string.settings_desktop_sync_tls_turn_off
                else R.string.settings_desktop_sync_tls_turn_on
            ) { _, _ -> desktopSyncTlsSubject.onNext(!on) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * The address to type into the computer's browser, large, on the page itself. With none
     * to give, why not; with HTTPS on, what to do when the browser warns.
     */
    private fun showDesktopSyncAddress() {
        val view = binding.desktopSyncAddress
        val enabled = filePrefs.desktopSyncEnabled.get()
        view.isVisible = enabled
        if (!enabled || openSection != binding.sectionDesktop.id) return

        val context = view.context
        val vpnOnly = filePrefs.desktopSyncVpnOnly.get()
        val tls = filePrefs.desktopSyncTls.get()
        val all = DesktopSyncService.reachableAddresses(context)
        val shown = desktopSyncShownAddresses(all, vpnOnly, DesktopSyncService.VPN_LABELS)

        val textSize = filePrefs.textSize.get()
        val small = TextViewStyler.sizeFor(TextViewStyler.SIZE_SECONDARY, textSize) ?: return
        val primary = TextViewStyler.sizeFor(TextViewStyler.SIZE_PRIMARY, textSize) ?: return
        // A third larger than a row's title, up to 30 sp unless the titles are larger still.
        val large = maxOf(primary, minOf(primary * 4 / 3, 30f))

        val text = SpannableStringBuilder()
        fun line(words: String, size: Float) {
            if (text.isNotEmpty()) text.append('\n')
            val start = text.length
            text.append(words)
            text.setSpan(RelativeSizeSpan(size / large), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (shown.isEmpty()) {
            line(
                context.getString(
                    if (vpnOnly && all.isNotEmpty()) R.string.settings_desktop_sync_page_vpn_only
                    else R.string.settings_desktop_sync_link_none
                ),
                small
            )
        } else {
            line(context.getString(R.string.settings_desktop_sync_code_intro), small)
            shown.forEach { (label, host) ->
                val url = DesktopSyncService.linkUrl(tls, host, DesktopSyncService.PORT)
                // With one address there is nothing to tell apart.
                if (shown.size > 1) line(label, small)
                line(url.substringBefore("://") + "://", small)
                line(url.substringAfter("://"), large)
            }
            if (tls) line(context.getString(R.string.settings_desktop_sync_tls_warning), small)
        }

        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, large)
        if (view.text.toString() != text.toString()) view.text = text
    }

    override fun showDesktopSyncBrowsers(
        browsers: List<com.wanderwildwood.kotozute.feature.desktopsync.PairedBrowsers.Browser>
    ) {
        val activity = activity ?: return
        if (browsers.isEmpty()) {
            activity.einkDialog()
                .setTitle(R.string.settings_desktop_sync_browsers_title)
                .setMessage(R.string.settings_desktop_sync_browsers_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        // At most eight, so the list fits without paging. A row says what the browser told us
        // about itself and when it was last used; tapping one asks before forgetting it.
        val dateFormat = android.text.format.DateFormat.getMediumDateFormat(activity)
        val rows = browsers.map { b ->
            activity.getString(
                R.string.settings_desktop_sync_browser_row, b.label, dateFormat.format(java.util.Date(b.lastUsed))
            )
        }.toTypedArray<CharSequence>()
        activity.einkDialog()
            .setTitle(R.string.settings_desktop_sync_browsers_title)
            .setItems(rows) { _, which ->
                val browser = browsers[which]
                activity.einkDialog()
                    .setTitle(activity.getString(R.string.settings_desktop_sync_forget_title, browser.label))
                    .setMessage(R.string.settings_desktop_sync_forget_message)
                    .setPositiveButton(R.string.settings_desktop_sync_forget) { _, _ ->
                        desktopSyncForgetSubject.onNext(browser.id)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun showSignalLink() {
        activity?.let { it.startActivity(com.wanderwildwood.kotozute.feature.signal.SignalLinkActivity.intent(it)) }
    }

    override fun showMovingReply() {
        activity?.let { it.startActivity(com.wanderwildwood.kotozute.feature.moving.MovingReplyActivity.intent(it)) }
    }

    override fun showAppLock() {
        activity?.let { it.startActivity(com.wanderwildwood.kotozute.feature.lock.AppLockActivity.intent(it)) }
    }

    override fun showSignalDevices() {
        activity?.let { it.startActivity(com.wanderwildwood.kotozute.feature.signal.SignalDevicesActivity.intent(it)) }
    }

    override fun showSignalRegister() {
        activity?.let { it.startActivity(com.wanderwildwood.kotozute.feature.signal.SignalRegisterActivity.intent(it)) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_EXPORT_FOLDER) {
            // A cancelled pick is not a failure worth saying anything about.
            data?.data?.let { folder -> pendingExportFolder = folder.toString() }
            return
        }
        if (requestCode == PICK_BACKUP_FOLDER) {
            data?.data?.let { folder -> pendingBackupFolder = folder.toString() }
            return
        }
    }

    /**
     * Asks for the account's own profile name and sends it.
     *
     * Two fields, because a profile carries two and joining them here would guess at where
     * one ends -- see `ProfileNames`, which puts a CJKV name in the order its owner writes it
     * and cannot do that from a single string.
     *
     * ⚠ Off the main thread: this is a network write. And reported either way, because an
     * account whose name did not save looks identical from this screen to one whose name did.
     */
    override fun askSignalProfileName() {
        val context = activity ?: return
        val column = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val given = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(context).apply {
            hint = context.getString(R.string.signal_register_given_name)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            maxLines = 1
        }
        val family = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(context).apply {
            hint = context.getString(R.string.signal_register_family_name)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            maxLines = 1
        }
        column.addView(given)
        column.addView(family)

        context.einkDialog()
            .setTitle(R.string.settings_signal_profile_name_title)
            .setMessage(R.string.signal_register_name_hint)
            .setView(column)
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.signal_register_save_name) { _, _ ->
                val g = given.text.toString().trim()
                val f = family.text.toString().trim()
                // Signal's own rule: no given name is no name, whatever the family field says.
                if (g.isEmpty()) {
                    Toast.makeText(context, R.string.signal_register_name_hint, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                // Handed to the presenter rather than sent from here: the controller owns
                // no repository, and the one place that talks to Signal stays the one place.
                signalProfileNameSubject.onNext(g to f)
            }
            .show()
    }

    /**
     * The proxy's host and port, in one dialog. Checked here, so nothing unusable is stored:
     * a bad address with the switch on would block every connection (see `SocksSetting`).
     */
    override fun askSignalProxyAddress(host: String, port: Int) {
        val context = activity ?: return
        val column = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val hostField = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(context).apply {
            hint = context.getString(R.string.settings_signal_proxy_host)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            maxLines = 1
            setText(host)
        }
        val portField = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(context).apply {
            hint = context.getString(R.string.settings_signal_proxy_port)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            maxLines = 1
            setText(port.toString())
        }
        column.addView(hostField)
        column.addView(portField)

        context.einkDialog()
            .setTitle(R.string.settings_signal_proxy_address_title)
            .setMessage(R.string.settings_signal_proxy_hint)
            .setView(column)
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.button_save) { _, _ ->
                val h = com.wanderwildwood.kotozute.signalstore.SocksSetting.normalizeHost(hostField.text.toString())
                val p = com.wanderwildwood.kotozute.signalstore.SocksSetting.parsePort(portField.text.toString())
                if (p == null || !com.wanderwildwood.kotozute.signalstore.SocksSetting.isValidHost(h)) {
                    Toast.makeText(context, R.string.settings_signal_proxy_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                signalProxyAddressSubject.onNext(h to p)
            }
            .show()
    }

    override fun showSignalProfileNameResult(failure: String?) {
        // ⚠ Called from the presenter's network thread. A Toast made there has no Looper and
        // throws -- which took the whole app down the moment a new name had been saved.
        activity?.runOnUiThread {
            val context = activity ?: return@runOnUiThread
            val message = if (failure == null) {
                context.getString(R.string.signal_profile_name_saved)
            } else {
                context.getString(R.string.signal_profile_name_failed, failure)
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    /** Arm-and-confirm, for the same reason the reset row is: it destroys messages. */
    override fun askSignalUnpair() {
        if (unpairArmed) {
            disarmUnpair()
            signalUnpairSubject.onNext(Unit)
            return
        }
        unpairArmed = true
        binding.signalUnpair.title = activity?.getString(R.string.settings_signal_unpair_armed).orEmpty()
        binding.signalUnpair.summary = activity?.getString(R.string.settings_signal_unpair_armed_summary)
        activity?.armedWatch()?.arm(disarmUnpairRunnable)
    }

    override fun showSwipeActions() {
        router.pushController(RouterTransaction.with(SwipeActionsController())
                .pushChangeHandler(QkChangeHandler())
                .popChangeHandler(QkChangeHandler()))
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        inflater.inflate(R.menu.settings, menu)
        setAboutVisible(menu)
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean = when (item.itemId) {
        R.id.about -> {
            aboutDialog.show()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    /**
     * About describes the app, not the section you happen to be standing in, so it is offered on
     * the settings list itself and withdrawn once a section is open.
     */
    private fun setAboutVisible(menu: Menu?) {
        menu?.findItem(R.id.about)?.isVisible =
                openSection == 0 || openSection == binding.sectionRoot.id
    }

    companion object {
        /** Glance's door, through the exported alias LockScreenSetting in the manifest. */
        const val ACTION_LOCK_SCREEN_SETTING = "com.wanderwildwood.kotozute.action.LOCK_SCREEN_SETTING"

        /** android:tag of a group heading in settings_controller.xml; it also pages with its first row. */
        private const val HEADING_TAG = com.wanderwildwood.kotozute.common.widget.PagingScrollView.KEEP_WITH_NEXT
    }

}
