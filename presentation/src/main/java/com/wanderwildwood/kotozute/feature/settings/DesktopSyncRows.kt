package com.wanderwildwood.kotozute.feature.settings

/**
 * Whether Settings shows "Paired browsers" and "Forget all browsers". Both follow one rule: shown
 * while Desktop Sync is on, and also while it is off as long as a browser is still paired, so a
 * browser can be forgotten without turning the server on. Off with nothing paired, there is
 * nothing to list or forget, and the pairing that would add one needs the server on.
 */
internal fun desktopSyncBrowserRowsShown(enabled: Boolean, paired: Int): Boolean = enabled || paired > 0

/**
 * The addresses worth typing into a computer, as label to URL: with "VPN only" on, only those
 * over a VPN, since the server refuses the rest.
 */
internal fun desktopSyncShownAddresses(
    addresses: List<Pair<String, String>>,
    vpnOnly: Boolean,
    vpnLabels: Set<String>
): List<Pair<String, String>> = addresses.filter { !vpnOnly || it.first in vpnLabels }
