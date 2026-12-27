package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.signal.SignalName

/** Which of a group's senders are still shown without a name of their own. */
object SenderNames {

    /**
     * @param senders service id to number, for everybody who has written in the group.
     * @param names what the screen shows now, by service id.
     * @return those with no name read yet, or shown only by their number or as "Unknown".
     */
    fun unnamed(senders: Map<String, String>, names: Map<String, String>): Set<String> =
        senders.filter { (id, number) ->
            val shown = names[id]
            shown.isNullOrBlank() || shown == SignalName.of(name = "", number = number, serviceId = id)
        }.keys
}
