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
package com.wanderwildwood.kotozute.model

import io.realm.RealmList
import io.realm.RealmObject
import io.realm.annotations.Index
import io.realm.annotations.PrimaryKey

open class Conversation(
    @PrimaryKey var id: Long = 0,
    @Index var archived: Boolean = false,
    @Index var blocked: Boolean = false,
    @Index var pinned: Boolean = false,
    var recipients: RealmList<Recipient> = RealmList(),
    var lastMessage: Message? = null,
    var draft: String = "",
    var draftDate: Long = 0,

    var blockingClient: Int? = null,
    var blockReason: String? = null,

    var name: String = "", // custom title

    var sendAsGroup: Boolean = true,

    /**
     * When this conversation was put in Deleted, or 0. Nothing is removed until it has been
     * there 30 days (see DeletedFolder); until then it is left out of every list and count.
     */
    var deletedAt: Long = 0,
) : RealmObject() {

    val date: Long get() = lastMessage?.date ?: if (draft.isNotEmpty()) draftDate else 0
    val snippet: String? get() = lastMessage?.getSummary()
    val unread: Boolean get() = lastMessage?.read == false
    val me: Boolean get() = lastMessage?.isMe() == true

    fun getTitle(): String {
        return name.takeIf { it.isNotBlank() }
            ?: groupTitle()
            ?: recipients.joinToString { recipient -> recipient.getDisplayName() }
    }

    /**
     * The name of a contact group whose members are exactly this conversation's people, or null.
     * People are matched through their contacts, which are found for a number whatever way it was
     * written, so a group text started elsewhere still finds the group. A name given to the
     * conversation by hand comes first; two groups with the same people give the first by name.
     */
    private fun groupTitle(): String? {
        if (recipients.size < 2 || !isManaged || !isValid) return null
        val people = recipients.map { it.contact?.lookupKey ?: return null }.toSet()
        if (people.size != recipients.size) return null
        return realm.where(ContactGroup::class.java)
            .sort("title")
            .findAll()
            .firstOrNull { group -> group.contacts.size == people.size && group.contacts.map { it.lookupKey }.toSet() == people }
            ?.title
    }

}
