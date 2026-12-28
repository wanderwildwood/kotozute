package com.wanderwildwood.kotozute.util

/**
 * Which conversations stay quiet, on both rails: one rule, asked by the notifications, the
 * menus, the lock screen's count and the browser's page, so none of them can disagree.
 *
 * Ordinarily a conversation is quiet when it has been muted. With "Only notify for chats I
 * choose" on, every conversation is quiet until it is chosen, new ones included; choosing is
 * the same Unmute as before. The choice is kept beside the mutes and never written over them,
 * so switching it off gives back every mute as it was. For Signal it matters twice: a mute is
 * the account's and reaches its other devices, and this choice is only this phone's.
 */
object QuietChats {

    fun textKey(threadId: Long) = "text:$threadId"

    fun signalKey(threadKey: String) = "signal:$threadKey"

    fun isQuiet(onlyChosen: Boolean, chosen: Set<String>, key: String, muted: Boolean): Boolean =
        muted || (onlyChosen && key !in chosen)
}
