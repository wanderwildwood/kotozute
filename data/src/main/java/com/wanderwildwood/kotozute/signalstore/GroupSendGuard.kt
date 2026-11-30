package com.wanderwildwood.kotozute.signalstore

import org.whispersystems.signalservice.api.SignalServiceMessageSender
import org.whispersystems.signalservice.api.messages.SendMessageResult
import org.whispersystems.signalservice.internal.push.http.PartialSendCompleteListener

/**
 * Tells a group send that never left apart from one that reached its members and then threw.
 *
 * The library's client-side fan-out (`SignalServiceMessageSender.sendDataMessage` for a list)
 * sends to every member, calls `onMessageSent`, and only then sends the transcript to this
 * account's other devices. A refusal of that last step -- a rate limit, typically -- came out
 * exactly like a send that never left: "Nothing was sent", while the members were reading it,
 * and "send again" gave each of them a second copy. A member's own failure is thrown the same
 * way, after the others have been sent to, because the fan-out delays errors until every send
 * is in.
 *
 * [Delivery] is handed to the send as both its events and its partial-send listener, so what
 * reached whom is known whichever step threw. The one-to-one form is `SignalSender.Delivery`.
 */
internal object GroupSendGuard {

    sealed interface Outcome {
        /** The send returned: every member has a result. */
        data class Finished(val results: List<SendMessageResult>) : Outcome

        /**
         * At least one member had it, and then something threw. A sent message.
         * [membersDone] says the throw came after every member, from the transcript.
         */
        data class ReachedThenThrew(
            val results: List<SendMessageResult>,
            val reached: List<SendMessageResult>,
            val membersDone: Boolean,
            val failure: Throwable
        ) : Outcome

        /** Nobody had it. */
        data class Threw(val failure: Throwable) : Outcome
    }

    /** Runs [send] with a fresh [Delivery] and says which of the three it was. */
    fun run(send: (Delivery) -> List<SendMessageResult>): Outcome {
        val delivery = Delivery()
        return try {
            Outcome.Finished(send(delivery))
        } catch (t: Throwable) {
            val results = delivery.results()
            val reached = results.filter { it.isSuccess }
            if (reached.isEmpty()) Outcome.Threw(t)
            else Outcome.ReachedThenThrew(results, reached, delivery.membersDone, t)
        }
    }

    /**
     * What a group send reached, member by member, and whether the members were all done.
     * The library calls [onPartialSendComplete] for each member as their send completes, and
     * [onMessageSent] once the members are done and before the transcript goes.
     */
    class Delivery : SignalServiceMessageSender.LegacyGroupEvents, PartialSendCompleteListener {

        private val completed = java.util.Collections.synchronizedList(mutableListOf<SendMessageResult>())

        @Volatile
        var membersDone = false
            private set

        fun results(): List<SendMessageResult> = synchronized(completed) { completed.toList() }

        override fun onPartialSendComplete(result: SendMessageResult) {
            completed.add(result)
        }

        override fun onMessageEncrypted() = Unit
        override fun onMessageSent() {
            membersDone = true
        }
        override fun onSyncMessageEncrypted() = Unit
        override fun onSyncMessageSent() = Unit
    }
}
