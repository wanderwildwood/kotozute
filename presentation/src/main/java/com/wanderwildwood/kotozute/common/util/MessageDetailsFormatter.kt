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
package com.wanderwildwood.kotozute.common.util

import android.content.Context
import com.google.android.mms.pdu_alt.MultimediaMessagePdu
import com.google.android.mms.pdu_alt.PduHeaders
import com.google.android.mms.pdu_alt.PduPersister
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.model.Message
import com.wanderwildwood.kotozute.model.Recipient
import com.wanderwildwood.kotozute.util.PhoneNumberUtils
import com.wanderwildwood.kotozute.util.tryOrNull
import java.util.Locale
import javax.inject.Inject

class MessageDetailsFormatter @Inject constructor(
    private val context: Context,
    private val dateFormatter: DateFormatter,
    private val phoneNumberUtils: PhoneNumberUtils
) {

    /** @param people who is in the conversation, for the names that go with the numbers. */
    fun format(message: Message, people: List<Recipient>): String {
        val builder = StringBuilder()

        message.type
            .takeIf { it.isNotBlank() }
            ?.uppercase(Locale.getDefault())
            ?.let { context.getString(R.string.compose_details_type, it) }
            ?.let(builder::appendLine)

        if (message.isSms()) {
            message.address
                .takeIf { it.isNotBlank() && !message.isMe() }
                ?.let { person(it, people) }
                ?.let { context.getString(R.string.compose_details_from, it) }
                ?.let(builder::appendLine)

            message.address
                .takeIf { it.isNotBlank() && message.isMe() }
                ?.let { person(it, people) }
                ?.let { context.getString(R.string.compose_details_to, it) }
                ?.let(builder::appendLine)
        } else {
            val pdu = tryOrNull {
                PduPersister.getPduPersister(context)
                    .load(message.getUri())
                        as MultimediaMessagePdu
            }

            // The message carries each number as whoever sent it wrote it, so they are put in one form here.
            // A sent one names no sender, only the mark that asks the carrier to fill this phone's number in.
            pdu?.from?.string
                ?.takeIf { it.isNotBlank() && it != PduHeaders.FROM_INSERT_ADDRESS_TOKEN_STR }
                ?.let { person(it, people) }
                ?.let { context.getString(R.string.compose_details_from, it) }
                ?.let(builder::appendLine)

            pdu?.to
                ?.mapNotNull { it?.string }
                ?.filter { it.isNotBlank() }
                ?.let { everybody(it, people) }
                ?.takeIf { it.isNotBlank() }
                ?.let { context.getString(R.string.compose_details_to, it) }
                ?.let(builder::appendLine)
        }

        message.date
            .takeIf { it > 0 && message.isMe() }
            ?.let(dateFormatter::getDetailedTimestamp)
            ?.let { context.getString(R.string.compose_details_sent, it) }
            ?.let(builder::appendLine)

        message.dateSent
            .takeIf { it > 0 && !message.isMe() }
            ?.let(dateFormatter::getDetailedTimestamp)
            ?.let { context.getString(R.string.compose_details_sent, it) }
            ?.let(builder::appendLine)

        message.date
            .takeIf { it > 0 && !message.isMe() }
            ?.let(dateFormatter::getDetailedTimestamp)
            ?.let { context.getString(R.string.compose_details_received, it) }
            ?.let(builder::appendLine)

        message.dateSent
            .takeIf { it > 0 && message.isMe() }
            ?.let(dateFormatter::getDetailedTimestamp)
            ?.let { context.getString(R.string.compose_details_delivered, it) }
            ?.let(builder::appendLine)

        message.errorCode
            .takeIf { it != 0 && message.isSms() }
            ?.let { context.getString(R.string.compose_details_error_code, it) }
            ?.let(builder::appendLine)

        return builder.toString().trim()
    }

    /** Several people go one to a line, in the order the conversation's own page lists them. */
    private fun everybody(numbers: List<String>, people: List<Recipient>): String {
        if (numbers.size == 1) return person(numbers.single(), people)
        return PeopleOrder.sorted(numbers, { nameOf(it, people) }, phoneNumberUtils::displayNumber)
            .joinToString("") { "\n" + person(it, people) }
    }

    private fun person(number: String, people: List<Recipient>): String =
        listOfNotNull(nameOf(number, people), phoneNumberUtils.displayNumber(number)).joinToString(", ")

    private fun nameOf(number: String, people: List<Recipient>): String? =
        people.firstOrNull { phoneNumberUtils.compare(it.address, number) }?.contact?.name?.takeIf { it.isNotBlank() }

}