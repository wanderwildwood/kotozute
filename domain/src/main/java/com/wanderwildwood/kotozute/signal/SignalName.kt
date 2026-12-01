package com.wanderwildwood.kotozute.signal

/**
 * What to call somebody on the Signal rail when the account has not said.
 *
 * One place, because the app meets the same person in many lists -- the inbox, a new
 * message, a notification, a group's sender lines, a quote, a mention, Desktop Sync -- and a
 * different fallback in each makes one person read as several. The order is Signal's
 * (`Recipient.getDisplayName` upstream): a name, then their number, then their username, and
 * then the word "Unknown".
 *
 * Never a piece of the service id. This used to end in its first eight characters, which
 * read as a name and was not one: a thread reached through a phone-number identity showed
 * "PNI:" and four characters of hexadecimal at the top of the screen. Signal says "Unknown"
 * there, and so does this app; the id stays what it is, a key, and nothing in a list, a
 * notification or a mention is matched on the label.
 */
object SignalName {

    /**
     * The word for "nobody has said who this is", in the phone's language.
     *
     * Set from strings.xml when the app starts (this module has no resources of its own); the
     * English default is what the JVM tests and anything running before that see.
     */
    @Volatile
    var unknown: String = "Unknown"
        private set

    fun setUnknown(label: String) {
        if (label.isNotBlank()) unknown = label
    }

    fun of(name: String, number: String, serviceId: String): String =
        of(name, number, username = "", serviceId = serviceId)

    /**
     * The same order Signal falls through.
     *
     * A username sits **below** the phone number, which is Signal's order and not an obvious
     * one: someone who has shared their number has already told you who they are, while a
     * username is what is left when they have not.
     *
     * [serviceId] is consulted only for one thing: a counterpart this app keys by a phone
     * number ("+" and digits) has that number as its id, and it is shown as the number it is.
     */
    fun of(name: String, number: String, username: String, serviceId: String): String = when {
        name.isNotBlank() -> name
        number.isNotBlank() -> number
        username.isNotBlank() -> username
        isPhoneNumber(serviceId) -> serviceId
        else -> unknown
    }

    /** Whether [label] is the stand-in rather than anything somebody is called. */
    fun isUnknown(label: String): Boolean = label == unknown

    private fun isPhoneNumber(id: String): Boolean =
        id.length > 1 && id[0] == '+' && id.drop(1).all { it.isDigit() }
}
