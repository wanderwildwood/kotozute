package com.wanderwildwood.kotozute.feature.contacts

import com.wanderwildwood.kotozute.feature.compose.editing.ComposeItem

/**
 * Who a picture, a file or words from another app can be given to on Signal: the conversations
 * first, groups among them, in the order of the conversation list, then everybody else.
 */
object SignalShareList {

    /** A conversation as the list needs it. [open]: a message can be written in it. */
    data class Chat(val threadKey: String, val name: String, val number: String, val open: Boolean)

    /**
     * [chats] are those on the conversation list and [archived] the put-away ones. A message
     * request, or a group that has been ended, takes no message and is offered nowhere.
     */
    fun of(
        chats: List<Chat>,
        archived: List<Chat>,
        people: List<ComposeItem.SignalPerson>
    ): List<ComposeItem.SignalPerson> {
        val names = people.associateBy { it.threadKey }
        fun rows(from: List<Chat>) = from.filter { it.open }.map { chat ->
            names[chat.threadKey] ?: ComposeItem.SignalPerson(chat.threadKey, chat.name, chat.number)
        }
        val closed = (chats + archived).filterNot { it.open }.map { it.threadKey }.toSet()
        // An archived person is among the people anyway; an archived group is in no other list.
        val groups = archived.filter { it.threadKey.startsWith("group:") }
        return (rows(chats) + people.filter { it.threadKey !in closed } + rows(groups))
            .distinctBy { it.threadKey }
    }
}
