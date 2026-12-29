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

import com.wanderwildwood.kotozute.repository.SyncRepository
import com.wanderwildwood.kotozute.util.Preferences

data class SettingsState(
    val black: Boolean = false,
    val autoColor: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val sendDelaySummary: String = "",
    val sendDelayId: Int = 0,
    val groupMessagesSummary: String = "",
    val groupMessagesId: Int = 0,
    val signatureEnabled: Boolean = true,
    val deliveryEnabled: Boolean = false,
    val readReceiptsEnabled: Boolean = false,
    val unreadAtTopEnabled: Boolean = false,
    val keepMutedArchived: Boolean = false,
    val allOnlyPeopleEnabled: Boolean = false,
    val silenceUnknownSenders: Boolean = false,
    val keepDeleted: Boolean = true,
    /** Anything in Deleted. Its row shows while the switch is on, or while this is true. */
    val deletedHasAny: Boolean = false,
    val darkMode: Boolean = false,
    val lockScreenEnabled: Boolean = true,
    val signature: String = "",
    val textSizeSummary: String = "",
    val textSizeId: Int = Preferences.TEXT_SIZE_NORMAL,
    val splitSmsEnabled: Boolean = false,
    val stripUnicodeEnabled: Boolean = false,
    val mobileOnly: Boolean = false,
    val autoDelete: Int = 0,
    val longAsMms: Boolean = false,
    val maxMmsSizeSummary: String = "100KB",
    val maxMmsSizeId: Int = 100,
    val messageLinkHandlingSummary: String = "Ask before opening",
    val messageLinkHandlingId: Int = 2,
    val disableScreenshotsEnabled: Boolean = false,
    val syncProgress: SyncRepository.SyncProgress = SyncRepository.SyncProgress.Idle,
    val desktopSyncSummary: String = "",
    val desktopSyncEnabled: Boolean = false,
    /** "2 browsers", "None yet": how many browsers are paired. */
    val desktopSyncBrowsersSummary: String = "",
    /** How many browsers are paired; with Desktop Sync off, the rows to forget them show only when some are. */
    val desktopSyncBrowsersCount: Int = 0,
    val desktopSyncVpnOnly: Boolean = true,
    val signalPaired: Boolean = false,
    val signalEnabled: Boolean = false,
    /** This phone is a device on the account. */
    val signalLinkedDirectly: Boolean = false,
    /**
     * This phone is the account's **primary**, not a linked device -- so it owns the profile.
     *
     * Separate from [signalLinkedDirectly], which is true for both. Only a primary may write
     * the account's own name.
     */
    val signalIsPrimary: Boolean = false,
    /** Desktop Sync serves over TLS. See [Preferences.desktopSyncTls]. */
    val desktopSyncTls: Boolean = false,
    /** Desktop Sync also listens over Iroh. See [Preferences.desktopSyncIroh]. */
    val desktopSyncIroh: Boolean = false,
    val signalStatusSummary: String = "",
    val signalKeepConnected: Boolean = false,
    /** The SOCKS proxy. See [com.wanderwildwood.kotozute.util.Preferences.signalProxyEnabled]. */
    val signalProxyEnabled: Boolean = false,
    val signalProxyHost: String = com.wanderwildwood.kotozute.util.Preferences.SIGNAL_PROXY_DEFAULT_HOST,
    val signalProxyPort: Int = com.wanderwildwood.kotozute.util.Preferences.SIGNAL_PROXY_DEFAULT_PORT,
    /** See [com.wanderwildwood.kotozute.util.Preferences.signalGroupsOneByOne]. */
    val signalGroupsOneByOne: Boolean = false,
    val signalWeave: Boolean = true,
    val signalOpensFirst: Boolean = false,
    val markSmsRows: Boolean = false,
    val askDefaultSms: Boolean = true,
    val signalReadReceipts: Boolean = false,
    val signalTypingIndicators: Boolean = true
)
