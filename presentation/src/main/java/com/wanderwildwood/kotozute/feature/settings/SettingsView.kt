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

import com.wanderwildwood.kotozute.common.base.QkViewContract
import com.wanderwildwood.kotozute.common.widget.PreferenceView
import io.reactivex.Observable

interface SettingsView : QkViewContract<SettingsState> {
    fun preferenceClicks(): Observable<PreferenceView>

    /** Shows what was recorded the last few times the app stopped, and offers to send it. */
    fun showCrashLog(log: String)

    /** Arm-and-confirm, then removes the message files that were set aside as unreadable. */
    fun askRemoveSetAside()

    /** Arm-and-confirm, then removes the Signal attachments whose key is gone for good. */
    fun askRemoveUnreadableAttachments()
    fun aboutLongClicks(): Observable<*>
    fun textSizeSelected(): Observable<Int>
    fun sendDelaySelected(): Observable<Int>
    fun groupMessagesSelected(): Observable<Int>
    fun signatureChanged(): Observable<String>
    fun autoDeleteChanged(): Observable<Int>
    fun mmsSizeSelected(): Observable<Int>
    fun photoQualitySelected(): Observable<Int>
    fun messageLinkHandlingSelected(): Observable<Int>
    fun desktopSyncResetConfirmed(): Observable<*>

    /** A paired browser's id, after "Forget" was confirmed for it. */
    fun desktopSyncForgetConfirmed(): Observable<String>
    fun signalUnpairConfirmed(): Observable<*>

    /** The one-off offer to read the account's contact list, answered yes. */
    fun signalFetchContactsConfirmed(): Observable<*>

    fun signalDiscoverContactsConfirmed(): Observable<*>

    /** The folder the reader picked to read an export from, as a tree uri. */
    fun signalExportFolderChosen(): Observable<String>

    /** The folder the reader picked to write a copy into. */
    fun signalBackupFolderChosen(): Observable<String>

    /** The key typed in to open a locked backup, with the folder it belongs to. */
    fun signalBackupKeyEntered(): Observable<Pair<String, String>>

    fun showTextSizePicker()
    fun showDelayDurationDialog()
    fun showGroupMessagesDialog()
    fun showSignatureDialog(signature: String)
    fun showSignalAboutDialog()
    fun showFilePickerDialog()
    fun showSignalUsernameDialog()
    fun showSignalNumberPrivacyDialog()
    fun showAutoDeleteDialog(days: Int)
    suspend fun showAutoDeleteWarningDialog(messages: Int): Boolean
    fun showMmsSizePicker()
    fun showPhotoQualityPicker()
    fun showMessageLinkHandlingDialogPicker()
    fun showDesktopSyncLinkDialog(urls: List<Pair<String, String>>, hiddenByVpnOnly: Boolean = false)
    fun askDesktopSyncReset()

    /** Says what HTTPS does and costs, and offers to switch it. [on] is how it stands now. */
    fun askDesktopSyncTls(on: Boolean)

    /** Whether HTTPS should now be on. */
    fun desktopSyncTlsConfirmed(): Observable<Boolean>

    /** The paired browsers, each with its label and when it was last used; tap one to forget it. */
    fun showDesktopSyncBrowsers(browsers: List<com.wanderwildwood.kotozute.feature.desktopsync.PairedBrowsers.Browser>)
    fun showSignalAccountDialog(account: com.wanderwildwood.kotozute.repository.SignalAccount?)
    fun chooseSignalExportFolder()
    fun chooseSignalBackupFolder()

    /** How far an import has got, on the row itself: it is the only thing that is happening. */
    fun showSignalImportProgress(messages: Int)
    fun showSignalImportResult(
        stats: com.wanderwildwood.kotozute.repository.SignalRepository.ImportStats?,
        failure: Throwable? = null
    )

    /** What asking Signal for the contact list came to. */
    fun showSignalFetchResult(what: String)

    /**
     * Offers to read the account's contact list, saying what that fetches and why.
     *
     * Shown once, on a phone that has just been linked and has no names to show. Not a
     * warning and not a step: a linked device works without it, it simply shows service ids
     * where names would be.
     */
    fun askFetchContacts()

    /** Confirms sending the address book's numbers to Signal's lookup, every time it is asked. */
    fun askDiscoverContacts()

    /** Ask for the digits that open a backup this app wrote. */
    fun askSignalBackupKey(folder: String)
    fun showSignalBackupKeyWrong(folder: String)

    /** How far a copy has got, and what it came to. */
    fun showSignalExportProgress(messages: Int)
    fun showSignalExportResult(
        stats: com.wanderwildwood.kotozute.repository.SignalRepository.ExportStats?,
        failure: Throwable?
    )


    fun showSignalLink()

    fun showSignalRegister()

    /** The linked-devices screen. Primary only. */
    fun showSignalDevices()
    fun showMovingReply()
    fun showAppLock()


    /** Ask for this account's own profile name. Primary only; see [SettingsState.signalIsPrimary]. */
    fun askSignalProfileName()

    /** The two name parts somebody entered. */
    fun signalProfileNameEntered(): Observable<Pair<String, String>>

    /** Null on success, or a reason to show. */
    fun showSignalProfileNameResult(failure: String?)

    /** Confirmed on the account dialog: make this linked phone the main device. */
    fun signalBecomeMainConfirmed(): Observable<*>

    /** How making this the main device went: null when it worked, else why not, in words. */
    fun showSignalBecomeMainResult(failure: String?)

    /** Ask for the SOCKS proxy's host and port, starting from what is stored. */
    fun askSignalProxyAddress(host: String, port: Int)

    /** A host and port somebody entered, already checked. */
    fun signalProxyAddressEntered(): Observable<Pair<String, Int>>

    fun askSignalUnpair()
    fun showSection(container: Int, title: Int)
    fun showSwipeActions()
}
