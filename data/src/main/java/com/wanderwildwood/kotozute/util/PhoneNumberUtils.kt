/*
 * Copyright (C) 2019 Moez Bhatti <moez.bhatti@gmail.com>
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
import android.telephony.PhoneNumberUtils
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import io.michaelrocks.libphonenumber.android.Phonenumber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PhoneNumberUtils @Inject constructor(context: Context) {

    private val countryCode = Locale.getDefault().country
    private val phoneNumberUtil = PhoneNumberUtil.createInstance(context)

    /**
     * Android's implementation is too loose and causes false positives
     * libphonenumber is stricter but too slow
     *
     * This method will run successfully stricter checks without compromising much speed
     */
    fun compare(first: String, second: String): Boolean {
        val normalizedFirst = normalizeNumber(first)
        val normalizedSecond = normalizeNumber(second)
        if (normalizedFirst.equals(normalizedSecond, true)) {
            return true
        }

        if (PhoneNumberUtils.compare(first, second)) {
            val matchType = phoneNumberUtil.isNumberMatch(normalizedFirst, normalizedSecond)
            if (matchType >= PhoneNumberUtil.MatchType.SHORT_NSN_MATCH) {
                return true
            }
        }

        return false
    }

    fun isPossibleNumber(number: CharSequence): Boolean {
        return parse(number) != null
    }

    fun isReallyDialable(digit: Char): Boolean {
        return PhoneNumberUtils.isReallyDialable(digit)
    }

    fun formatNumber(number: CharSequence): String {
        // PhoneNumberUtil doesn't maintain country code input
        return PhoneNumberUtils.formatNumber(number.toString(), countryCode) ?: number.toString()
    }

    /**
     * [number] in the one form its country uses, however it was written: "+12025550123", "12025550123" and
     * "202-555-0123" are all "(202) 555-0123" on a phone set to the United States. A number from another country keeps
     * its country code. What is not a whole phone number (a short code, a sender's name, an email address) stays as it is.
     */
    fun displayNumber(number: String): String {
        if (number.any { it.isLetter() }) return number
        val parsed = parse(number)?.takeIf(phoneNumberUtil::isValidNumber) ?: return number
        val isHome = parsed.countryCode == phoneNumberUtil.getCountryCodeForRegion(countryCode)
        return phoneNumberUtil.format(
            parsed,
            if (isHome) PhoneNumberUtil.PhoneNumberFormat.NATIONAL else PhoneNumberUtil.PhoneNumberFormat.INTERNATIONAL
        )
    }

    // Android's stripSeparators() removes letters too, so alphanumeric sender IDs
    // collapsed together and different senders compared as equal.
    fun normalizeNumber(number: String): String =
        number.filter { it.isLetterOrDigit() || it in "+*#" }

    /**
     * The number as Signal insists on seeing it, or null if it is not a real phone number.
     *
     * Contact discovery takes E.164 and nothing else, and it charges the account for every
     * number submitted -- so a shop's short code or a half-typed entry is not merely useless
     * here, it is quota spent to be told nothing. Validity is checked, not just parseability:
     * libphonenumber will happily parse things it knows are not dialable.
     */
    fun toE164(number: String): String? {
        val parsed = parse(number) ?: return null
        if (!phoneNumberUtil.isValidNumber(parsed)) return null
        return tryOrNull(false) {
            phoneNumberUtil.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164)
        }
    }

    private fun parse(number: CharSequence): Phonenumber.PhoneNumber? {
        return tryOrNull(false) { phoneNumberUtil.parse(number, countryCode) }
    }

}
