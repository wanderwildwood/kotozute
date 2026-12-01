package com.wanderwildwood.kotozute.signalstore

import org.signal.libsignal.metadata.certificate.SenderCertificate
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.network.NetworkResult
import org.signal.network.crypto.SealedSenderAccess
import org.signal.network.crypto.UnidentifiedAccess
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Sends without telling the server who is sending.
 *
 * Signal's envelope normally carries the sender's identity so the server can route the reply
 * and rate-limit. Sealed sender removes it: the sender is encrypted inside the envelope, and
 * the server is given only a token proving *someone* is allowed to send to this recipient.
 * What it protects is metadata -- who talks to whom, and how often -- which is the thing the
 * message encryption itself does not hide.
 *
 * It needs two things:
 *
 * 1. **A sender certificate**, from the server, proving this account may send as itself. It is
 *    short-lived, so it is cached with its expiry rather than for ever.
 * 2. **An access key for the recipient**, normally derived from their profile key -- which
 *    they only share with people they have chosen to.
 *
 * The second one used to end the matter: no profile key, no sealed sender, permanently. That
 * is not what Signal does, and it cost the protection in exactly the common case. A great many
 * people have sealed sender set to "anyone", for whom *any* key is accepted; and the only way
 * to find that out is to try. So a person we know nothing about is sent to with a random key,
 * and what happens next is written down -- see [recordOutcome]. The library falls back to an
 * identified send by itself when the server refuses, so the cost of guessing wrong is one
 * extra request, and the cost of never guessing was never protecting anybody's metadata.
 */
internal class SealedSender(
    private val connection: SignalConnection,
    private val contacts: SignalContactStore
) {

    /**
     * @return the access to send with, or null to send identified.
     */
    fun accessFor(recipientAci: String): SealedSenderAccess? =
        SealedSenderAccess.forIndividual(unidentifiedAccessFor(recipientAci))

    /**
     * The same access as [accessFor], before it is wrapped for a one-to-one send: what a
     * sender-key send takes, one per member (`GroupSendUtil`'s `RecipientData.getAccess`), and
     * what [SealedSenderAccess.forFanOutGroupSend] pairs with each member's group send token.
     */
    fun unidentifiedAccessFor(recipientAci: String): UnidentifiedAccess? {
        val mode = effectiveModeFor(recipientAci)
        val profileKeyBytes = contacts.profileKeyFor(recipientAci)
        val accessKey = when (keyFor(mode, profileKeyBytes != null)) {
            Key.None -> return null
            Key.Unrestricted -> UNRESTRICTED_KEY
            Key.Derived -> try {
                UnidentifiedAccess.deriveAccessKeyFrom(ProfileKey(profileKeyBytes!!))
            } catch (t: Throwable) {
                Timber.w(t, "signal send: could not derive an access key; sending identified")
                return null
            }
        }

        // ⚠ A different failure from the one above, and it used to read the same. `Key.None`
        // is a fact about *them* -- they do not accept sealed sender, or this device holds no
        // profile key for them -- and upstream sends identified in that case too. No
        // certificate is a fact about **us**, and upstream does not send at all: the whole
        // point of `SealedSenderConstraint` is that a send waits for a certificate rather than
        // going out identified without one.
        //
        // It still goes, because a send here has a person waiting on it rather than a job
        // queue to sit in -- but it says which of the two happened, because one of them is
        // this app quietly not keeping a promise it makes about itself.
        val cert = senderCertificate() ?: run {
            Timber.w("signal send: no sender certificate of our own; this message goes identified")
            return null
        }
        return try {
            UnidentifiedAccess(accessKey, cert, false)
        } catch (t: Throwable) {
            Timber.w(t, "signal send: could not build sealed sender access; sending identified")
            null
        }
    }

    /**
     * Remember how a send to this person actually went.
     *
     * Ported from `IndividualSendJob`, whose reasoning is worth keeping: a send that went out
     * sealed *without* a profile key proves they accept anything, which is worth knowing
     * because it means every future message to them can be sealed too. A send that had to fall
     * back proves the opposite, and stops this device guessing at them for ever.
     *
     * @param unidentified whether the message actually went out sealed.
     */
    fun recordOutcome(recipientAci: String, unidentified: Boolean) {
        val mode = effectiveModeFor(recipientAci)
        val had = contacts.profileKeyFor(recipientAci) != null
        val learned = modeAfter(mode, unidentified, had) ?: return
        contacts.setSealedSenderMode(recipientAci, learned)
    }

    /**
     * The mode to act on, which is not always the mode that was stored.
     *
     * ⚠ A recipient addressed only by a phone-number identity can never take sealed sender --
     * the access key is checked against an account, and there is no account id here yet. The
     * stored mode for such a row is meaningless, and before this it was read anyway: an
     * UNKNOWN row got a guessed key and a doomed sealed attempt, and then [recordOutcome]
     * wrote UNRESTRICTED against a PNI that can never accept anything.
     *
     * Signal computes the same override in both of its read paths rather than trusting the
     * column -- `SealedSenderAccessUtil.getEffectiveSealedSenderAccessMode` and
     * `Recipient.sealedSenderAccessMode` -- so it is computed once here and both readers use
     * it. DISABLED costs nothing beyond the metadata protection that was never available:
     * [keyFor] returns nothing, the send goes out identified, and [modeAfter] has nothing to
     * learn from a mode that was never really tried.
     */
    private fun effectiveModeFor(serviceId: String): Int =
        if (contacts.addressedOnlyByPni(serviceId)) SEALED_SENDER_DISABLED
        else contacts.sealedSenderModeFor(serviceId)

    /** What to send with. Separated from the sending so the rule itself can be tested. */
    internal enum class Key { None, Unrestricted, Derived }

    /**
     * Whether this account holds a sealed-sender certificate it may still send under.
     *
     * Upstream asks the same question before **anything** leaves the device.
     * `SealedSenderConstraint` is carried by every outgoing job there is -- individual sends,
     * group sends, every kind of receipt, reactions, deletes, resends, null messages, sender-key
     * distribution and all forty of the multi-device syncs -- and a job whose constraint is not
     * met does not run. It is not a question about the recipient; it is a question about us.
     *
     * @return true when a certificate is in hand and further from expiry than [RENEW_MARGIN_MS].
     */
    fun available(): Boolean = senderCertificate() != null

    /**
     * Our sender certificate, parsed: what a group send signs its sealed envelopes with
     * (`GroupSendEndorsements.sealedSenderCertificate`). Null when there is none to be had.
     */
    fun certificate(): SenderCertificate? = senderCertificate()?.let { bytes ->
        runCatching { SenderCertificate(bytes) }
            .onFailure { Timber.w(it, "signal send: our sender certificate would not parse") }
            .getOrNull()
    }

    /**
     * The certificate, fetched when there is not a usable one already.
     *
     * ⚠ The cache is on the companion, not the instance, and that is the whole point of it:
     * a [SignalSender] -- and with it this class -- is built fresh for every single operation,
     * so an instance-level cache was never read twice and every message paid for its own
     * certificate fetch. A round trip per message, invisible except as latency.
     */
    private fun senderCertificate(): ByteArray? {
        synchronized(Companion) {
            cached?.let {
                if (stillUsable(cachedExpiry, cachedAt, System.currentTimeMillis(), ServerClock.offset())) return it
            }
        }
        // The phone-number-privacy variant (includeE164=false), not the plain one.
        //
        // A sender certificate is shown to the *recipient*, and the ordinary one carries the
        // sender's phone number. For anyone who has our number that changes nothing; for
        // anyone who knows us only by username or through a group it hands them a phone
        // number they did not have. Signal uses this variant for exactly that reason, and
        // there is no case where including the number is the more private choice.
        SendTimings.current()?.count(SendTimings.Stage.CERTIFICATE, SendTimings.Count.CERT_FETCHED)
        return when (val result = connection.certificates.getSenderCertificateForPhoneNumberPrivacy()) {
            is NetworkResult.Success -> result.result.also { bytes ->
                synchronized(Companion) {
                    cached = bytes
                    // Its own expiry, less a margin. A certificate is valid for days, so this
                    // is not a fetch anyone will notice; using one past its expiry, on the
                    // other hand, is a message the recipient's client discards.
                    // The sooner of "nearly expired" and "a day old". Signal replaces its
                    // certificate every day on a timer (`RotateSenderCertificateListener`,
                    // INTERVAL = 1 day) rather than waiting for expiry, and a certificate is
                    // good for about a week -- so holding one to the end means carrying up to
                    // six days of whatever it asserts. After a number change that is six days
                    // of a certificate describing the old one: still signed, still unexpired,
                    // and no longer true.
                    cachedExpiry = expiryOf(bytes)
                    cachedAt = System.currentTimeMillis()
                }
                Timber.i("signal send: got a sender certificate")
            }
            else -> {
                Timber.w("signal send: no sender certificate (%s); sending identified", result)
                null
            }
        }
    }

    /**
     * When the server says this certificate stops being good.
     *
     * Read from the certificate rather than guessed at. If it cannot be parsed the answer is
     * "already expired", which costs a fetch next time and never sends with something bad.
     */
    private fun expiryOf(bytes: ByteArray): Long = try {
        SenderCertificate(bytes).expiration
    } catch (t: Throwable) {
        Timber.w(t, "signal send: could not read the certificate's expiry")
        0L
    }

    companion object {

        /**
         * Whether a certificate fetched at [fetchedAt] that expires at [expiry] may still be used.
         *
         * Both of these, so both halves can be tested:
         *
         * - More than a day from expiry, **by the server's clock**. The day is upstream's
         *   `SealedSenderConstraint.ROTATION_LEAD_TIME` (CERTIFICATE_EXPIRATION_BUFFER before
         *   5be9220226). The clock is upstream's since that commit:
         *   `SealedSenderAccessUtil.getSealedSenderCertificate` compares the expiry with
         *   `SignalStore.misc.estimatedServerTime`, and `SealedSenderConstraint.computeExpiresAt`
         *   adds `lastKnownServerTimeOffset`. The expiry is the server's own timestamp, so a
         *   phone clock two days slow would otherwise keep using a certificate the recipient's
         *   client has already refused, and one two days fast would throw good ones away.
         *   [serverOffset] is phone minus server ([ServerClock.offset]); null, the server not yet
         *   heard, falls back to the phone clock.
         * - Less than a day old, by the phone clock. Upstream replaces its certificate daily on a
         *   timer (`RotateSenderCertificateListener`) rather than holding one to the end -- after
         *   a number change, holding it means carrying up to six days of a certificate that
         *   describes the old number: still signed, still unexpired, and no longer true. An age
         *   is a difference of two readings of the same clock, so the offset does not enter it.
         *
         * ⚠ Upstream holds a send only once the certificate has actually expired; this app keeps
         * the stricter day's margin for the use itself, because it cannot hold a send a person is
         * waiting on (see `CertificateRenewalTest`).
         */
        internal fun stillUsable(expiry: Long, fetchedAt: Long, now: Long, serverOffset: Long?): Boolean {
            val serverNow = if (serverOffset == null) now else now - serverOffset
            return serverNow < expiry - RENEW_MARGIN_MS && now < fetchedAt + MAX_CERTIFICATE_AGE_MS
        }


        /**
         * Which access key a recipient in this state should be sent with.
         *
         * Signal's `getTargetUnidentifiedAccessKey`, case for case. The one worth naming is
         * unknown-with-no-profile-key: a random key, because a great many accounts accept
         * anything and trying is the only way to find out. Returning nothing there -- which is
         * what this used to do -- gave up the protection for everyone we had not been given a
         * profile key by.
         */
        internal fun keyFor(mode: Int, hasProfileKey: Boolean): Key = when {
            // Learned, not assumed: a send to this person already had to fall back. Guessing
            // again would be a wasted round trip on every message to them.
            mode == SEALED_SENDER_DISABLED -> Key.None
            mode == SEALED_SENDER_UNRESTRICTED -> Key.Unrestricted
            hasProfileKey -> Key.Derived
            // Enabled means their key is required and we do not have it. A guess is refused.
            mode == SEALED_SENDER_ENABLED -> Key.None
            else -> Key.Unrestricted
        }

        /**
         * What a send's outcome teaches, or null when it teaches nothing.
         *
         * Ported from `IndividualSendJob`. A send that went out sealed *without* a profile key
         * proves they accept anything; one that had to fall back proves the opposite and stops
         * this device guessing at them for ever.
         */
        internal fun modeAfter(mode: Int, unidentified: Boolean, hasProfileKey: Boolean): Int? = when {
            unidentified && mode == SEALED_SENDER_UNKNOWN && !hasProfileKey -> SEALED_SENDER_UNRESTRICTED
            unidentified && mode == SEALED_SENDER_UNKNOWN -> SEALED_SENDER_ENABLED
            !unidentified && mode != SEALED_SENDER_DISABLED -> SEALED_SENDER_DISABLED
            else -> null
        }

        /** Shared by every [SealedSender] in the process, because they are all the same account. */
        @Volatile private var cached: ByteArray? = null

        /** The cached certificate's own expiry: the server's timestamp, so server time. */
        @Volatile private var cachedExpiry = 0L

        /** When the cached certificate was fetched, by the phone clock. */
        @Volatile private var cachedAt = 0L

        /**
         * Throw away the cached certificate, because it describes a device that is gone.
         *
         * ⚠ Sharing the cache across the process is what makes it worth having, and it is
         * also what makes this necessary: linking again does not restart the app, so the
         * certificate issued to the *previous* device id and identity key sat in this
         * companion and was handed to sends for up to a day afterwards. Still signed, still
         * unexpired, and describing a device that no longer exists -- and nothing local would
         * notice, because the mismatch is only visible to the recipient.
         *
         * Signal does the same thing by enqueueing `RotateCertificateJob` at every point
         * registration commits (`RegistrationRepository` :258 and :266,
         * `AppRegistrationStorageController` :840 and :848). Fetching one here would mean a
         * network call inside the link; dropping it is enough, because the next send fetches
         * a fresh one anyway.
         */
        fun forgetCertificate() {
            synchronized(Companion) {
                cached = null
                cachedExpiry = 0L
                cachedAt = 0L
            }
        }

        /**
         * The key for a recipient who accepts anything: sixteen zero bytes.
         *
         * Signal's `SealedSenderAccessUtil.UNRESTRICTED_KEY`, and it is a constant there
         * because the value is not a secret and never was -- the server accepts it from
         * anybody for a recipient in that mode. This generated sixteen fresh random bytes per
         * send instead, which behaves identically and means no two sends can be compared: a
         * refused sealed send could not be reproduced, because the key it was refused with was
         * gone.
         *
         * ⚠ Shared and never written to. It is handed straight to `UnidentifiedAccess`, which
         * does not modify it.
         */
        internal val UNRESTRICTED_KEY = ByteArray(16)

        /**
         * How long before a certificate expires to stop using it.
         *
         * Renewed this long before the deadline, so a send never races it -- the clock here
         * and the server's need not agree to the minute.
         *
         * ⚠ A day, which is upstream's `SealedSenderConstraint.ROTATION_LEAD_TIME`. It was **one hour**,
         * which meant a message could go out under a certificate with ninety seconds left on
         * it -- and a certificate that expires between this device building the message and
         * the recipient's client checking it produces a message that client discards. This
         * phone watches the server for clock skew precisely because the two ends do not agree
         * about now; an hour is not enough room for a disagreement it already measures.
         *
         * Rarely load-bearing, because [MAX_CERTIFICATE_AGE_MS] refreshes daily anyway and a
         * certificate is good for about a week. It decides the case where the server issues a
         * short-lived one, and there the safe direction is upstream's.
         */
        private val RENEW_MARGIN_MS = TimeUnit.DAYS.toMillis(1)

        /** Signal's `RotateSenderCertificateListener.INTERVAL`. */
        private val MAX_CERTIFICATE_AGE_MS = TimeUnit.DAYS.toMillis(1)
    }
}
