package com.wanderwildwood.kotozute.signalstore

import org.signal.core.models.ServiceId
import org.whispersystems.signalservice.api.messages.SendMessageResult
import timber.log.Timber

/**
 * The order of one group send, apart from the library calls that do the work, so the order can
 * be tested with fakes. Upstream's `GroupSendUtil.sendMessage` from the split onwards; see
 * [SignalSender.sendToMembers] for what each step does on the wire.
 */
internal class GroupRoute(
    private val io: Io,
    /** Told which way the send really went, once it has. See [GroupRouteLedger]. */
    private val counted: (GroupRouteLedger.Route, String) -> Unit = GroupRouteCounter::sent
) {

    /** The work itself. The real one is in [SignalSender]; a test's is a fake. */
    interface Io {
        /** Our key for the group, replaced first if it is too old. */
        fun rotateIfOld()

        /**
         * The sender-key send to [targets]. [reached] is called with the members' results once
         * the multi-recipient send has gone and before the transcript; it may throw after.
         */
        fun senderKey(targets: List<ServiceId>, reached: (List<SendMessageResult>) -> Unit): List<SendMessageResult>

        /** The one-by-one send, which tells [delivery] as each member completes. */
        fun legacy(targets: List<ServiceId>, recipientUpdate: Boolean, delivery: GroupSendGuard.Delivery): List<SendMessageResult>

        /** The kept group is to be read again before the next send. */
        fun markStale()
    }

    /**
     * Sends by [split]. [senderKeyUsable] false sends the sender-key targets one by one too
     * (no usable endorsements or certificate, or [unusableReason]). See
     * [SignalSender.sendToMembers] for the rest.
     */
    fun send(
        split: GroupSendState.Split,
        senderKeyUsable: Boolean,
        delivery: GroupSendGuard.Delivery,
        bySenderKey: MutableSet<String>,
        /** Why [senderKeyUsable] is false, for [counted]. */
        unusableReason: String = "endorsement unusable"
    ): List<SendMessageResult> {
        val results = mutableListOf<SendMessageResult>()
        var legacy: List<ServiceId> = split.legacy
        var senderKeyWent = false
        var legacyWent = false
        var fallback = split.fallback
        var transcriptRefused: Throwable? = null
        try {
            if (split.senderKey.isNotEmpty()) {
                if (!senderKeyUsable) {
                    Timber.w("signal group send: the endorsements or our certificate are unusable; one by one for everybody")
                    legacy = split.senderKey + legacy
                    fallback = unusableReason
                } else {
                    io.rotateIfOld()
                    val legacyPending = legacy.isNotEmpty()
                    var reached = false
                    try {
                        val sent: List<SendMessageResult> = try {
                            io.senderKey(split.senderKey) { batch ->
                                batch.forEach { delivery.onPartialSendComplete(it) }
                                reached = true
                                if (!legacyPending) delivery.onMessageSent()
                            }
                        } catch (t: Throwable) {
                            // The members had it and the transcript after it was refused: a sent
                            // message. Kept to throw once the rest have been sent to.
                            if (!reached) throw t
                            transcriptRefused = t
                            delivery.results()
                        }
                        results += sent
                        senderKeyWent = true
                        sent.filter { it.isSuccess }.forEach { bySenderKey += it.address.serviceId.toString() }
                        Timber.i(
                            "signal group send: sender key reached %d of %d",
                            sent.count { it.isSuccess }, split.senderKey.size
                        )
                    } catch (e: org.whispersystems.signalservice.internal.push.exceptions.InvalidUnidentifiedAccessHeaderException) {
                        Timber.w(e, "signal group send: the server refused the endorsements; one by one, and the group is read again next time")
                        legacy = split.senderKey + legacy
                        fallback = "401"
                        io.markStale()
                    } catch (e: org.whispersystems.signalservice.api.push.exceptions.NotFoundException) {
                        Timber.w(e, "signal group send: somebody is not registered; one by one, and the group is read again next time")
                        legacy = split.senderKey + legacy
                        fallback = "not found"
                        io.markStale()
                    } catch (e: org.signal.libsignal.protocol.NoSessionException) {
                        Timber.w(e, "signal group send: no session; one by one")
                        legacy = split.senderKey + legacy
                        fallback = "no session"
                    } catch (e: org.signal.libsignal.protocol.InvalidKeyException) {
                        Timber.w(e, "signal group send: invalid key; one by one")
                        legacy = split.senderKey + legacy
                        fallback = "invalid key"
                    } catch (e: org.signal.libsignal.protocol.InvalidRegistrationIdException) {
                        Timber.w(e, "signal group send: invalid registration id; one by one")
                        legacy = split.senderKey + legacy
                        fallback = "invalid registration id"
                    }
                }
            }

            // A group of only ourselves still goes one by one, to nobody: the library then sends
            // our other devices their copy, which is upstream's `onlyTargetIsSelfWithLinkedDevice`.
            if (legacy.isNotEmpty() || !senderKeyWent) {
                // Upstream marks the second route a recipient update, so other devices merge its
                // transcript into the first rather than showing the message twice.
                results += io.legacy(legacy, senderKeyWent, delivery)
                legacyWent = true
            }
        } finally {
            // What went, once it has: a send that threw before anybody was sent to is not one.
            if (senderKeyWent || legacyWent) {
                val route = when {
                    senderKeyWent && legacy.isNotEmpty() -> GroupRouteLedger.Route.SPLIT
                    senderKeyWent -> GroupRouteLedger.Route.SENDER_KEY
                    else -> GroupRouteLedger.Route.ONE_BY_ONE
                }
                runCatching { counted(route, if (route == GroupRouteLedger.Route.SENDER_KEY) "" else fallback) }
            }
        }

        transcriptRefused?.let { throw it }
        return results
    }
}
