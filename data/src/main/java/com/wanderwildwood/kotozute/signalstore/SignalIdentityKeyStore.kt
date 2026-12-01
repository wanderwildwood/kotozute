package com.wanderwildwood.kotozute.signalstore

import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.state.IdentityKeyStore
import timber.log.Timber

/**
 * Who we are, and who we believe everyone else to be.
 *
 * Ported from signal-cli's `IdentityKeyStore` (GPL-3.0, as is this app), including its trust
 * policy, which is the part worth being careful about rather than inventing.
 *
 * libsignal calls every method here from native code, on whatever thread it happens to be on,
 * often in the middle of a cipher operation. Hence the single reentrant lock held by
 * [ProtocolDatabase] rather than anything finer-grained, and hence SQLite rather than Realm.
 */
internal class SignalIdentityKeyStore(
    private val db: ProtocolDatabase,
    private val accountIdType: Int
) : IdentityKeyStore {

    /**
     * The account's own key pair, stored as its two halves because that is how the
     * ProvisionMessage delivers them and how signal-cli keeps them.
     */
    override fun getIdentityKeyPair(): IdentityKeyPair = db.lock.withLockReentrant {
        db.readableDatabase.rawQuery(
            "SELECT identity_public, identity_private FROM account_identity WHERE account_id_type = ?",
            arrayOf(accountIdType.toString())
        ).use { c ->
            check(c.moveToFirst()) { "no account_identity row for type $accountIdType" }
            val public = c.getBlob(0)
            val private = c.getBlob(1)
            checkNotNull(public) { "identity key not set: this device has not been linked" }
            IdentityKeyPair(IdentityKey(public), org.signal.libsignal.protocol.ecc.ECPrivateKey(private))
        }
    }

    override fun getLocalRegistrationId(): Int = db.lock.withLockReentrant {
        db.readableDatabase.rawQuery(
            "SELECT registration_id FROM account_identity WHERE account_id_type = ?",
            arrayOf(accountIdType.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /**
     * Records a peer's identity key.
     *
     * Returns whether this replaced a different key, which is what libsignal uses to decide
     * that a session must be archived. Getting that answer wrong in the "unchanged" direction
     * leaves a session encrypting to a key the peer no longer holds.
     */
    override fun saveIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey
    ): IdentityKeyStore.IdentityChange = db.lock.withLockReentrant {
        val name = address.name
        val existing = loadIdentityKey(name)
        when {
            // ⚠ Never about ourselves, and **first**, which is where upstream puts it. It was
            // the third arm, below the insert, so the first sighting of this account's own key
            // wrote a row for it after all -- the one thing this arm exists to prevent. What it
            // wrote was harmless (the real key, at a trust level everything treats as fine),
            // but the point of the guard is that nothing in this path touches our own identity
            // at all: a key claiming to be this account's own is not a safety number to accept
            // or refuse, it is somebody else's key under our name, and acting on it would
            // archive our own devices' sessions and throw away the account's resend log on a
            // stranger's say-so.
            //
            // Upstream keeps a self row too, but writes it deliberately and marked VERIFIED --
            // `IdentityTableCleanupMigrationJob`, whose whole subject is "inconsistent state
            // for ourself in the identity table". Arriving at one by accident, through the
            // path that exists to judge *other* people's keys, is how that state gets
            // inconsistent in the first place.
            isSelfAddress(name) -> {
                if (existing != null && existing != identityKey) {
                    Timber.w("signal store: a different identity key for this account itself; ignoring it")
                }
                IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
            }

            existing == null -> {
                insertIdentity(name, identityKey, TRUSTED_UNVERIFIED)
                IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
            }
            existing == identityKey -> IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED

            else -> {
                // ⚠ How far it is demoted depends on where it was, which it did not.
                //
                // Upstream: a record that was VERIFIED or UNVERIFIED becomes UNVERIFIED --
                // blocked until a person looks at it -- and anything else becomes DEFAULT,
                // which is not blocked. Every changed key here became UNTRUSTED, so a contact
                // who simply reinstalled Signal stopped receiving anything until somebody
                // found the accept button, and that is most key changes.
                //
                // The three levels here map onto Signal's three: UNTRUSTED is its UNVERIFIED
                // (explicitly not trusted, sends stop) and TRUSTED_UNVERIFIED is its DEFAULT
                // (ordinary, sends go). So only somebody previously verified -- or already
                // distrusted -- stays stopped.
                //
                // ⚠ Without upstream's five-second window. `isNonBlockingApprovalRequired`
                // pauses a DEFAULT contact briefly after a change, and it needs a `firstUse`
                // and a `nonblockingApproval` this table does not have. The substance is the
                // prior-state rule; the pause is a UI nicety, and inventing an approximation
                // of it would be the thing this whole exercise exists to stop.
                val demoted = when (loadIdentity(name)?.trustLevel) {
                    TRUSTED_VERIFIED, UNTRUSTED -> UNTRUSTED
                    else -> TRUSTED_UNVERIFIED
                }
                insertIdentity(name, identityKey, demoted)
                // ⚠ And their other devices' sessions go with it. Recording the new key while
                // leaving those sessions in place means the next send to one of them is
                // encrypted against an identity this device has just decided it does not
                // trust -- and arrives as a message they cannot read, on one device only,
                // which reads as "some of your messages don't get through" rather than as
                // anything to do with a safety number.
                //
                // `SignalBaseIdentityKeyStore.saveIdentity` does exactly this on a replaced
                // key: archiveSiblingSessions, and forget any sender key shared with them.
                archiveSiblingSessions(address)
                // And drop what was kept to resend to them. See [SignalMessageLog.forget]:
                // it is all encrypted to the identity they have just stopped having.
                runCatching { SignalMessageLog(db).forget(name) }
                    .onFailure {
                        // ⚠ What this costs, in the words of [SignalMessageLog.forget] itself:
                        // everything kept for them is encrypted to the identity they have just
                        // stopped having, so answering a retry receipt with it hands back
                        // ciphertext they still cannot read and the same receipt comes round
                        // again. Nothing re-runs this; the entries leave on the age sweep, so
                        // the loop is bounded by that window rather than by anything here.
                        // Said plainly because it is a real cost, not a tidy-up that missed.
                        Timber.w(it, "signal store: could not drop the message log for them; stale entries until the sweep")
                    }
                // ⚠ And forget that our sender key was ever shared with them. Upstream does
                // this on the same branch -- `senderKeyShared().deleteAllFor(recipientId)` --
                // because the record says "this device already has our group key" and the
                // device it was true of is gone. Left behind, a group send would skip handing
                // the key to somebody who can no longer open anything we send to the group.
                runCatching {
                    db.writableDatabase.execSQL(
                        "DELETE FROM sender_key_shared WHERE address = ?", arrayOf<Any?>(name)
                    )
                }.onFailure {
                    // Recoverable, which is why it does not stop anything here. Left behind,
                    // the row claims they still hold our group key and the next group send
                    // skips handing it over -- so they cannot open it and say so, and the
                    // retry path (`SignalSender.forgetSharedState`) deletes this same row
                    // before resending. The cost of failing here is one group message they
                    // have to ask again for, not a group they are silently cut out of.
                    Timber.w(it, "signal store: could not forget the shared sender keys; the next retry clears it")
                }
                Timber.i(
                    "signal store: identity changed for a peer; recorded %s and sessions archived",
                    if (demoted == UNTRUSTED) "untrusted" else "trusted-unverified"
                )
                IdentityKeyStore.IdentityChange.REPLACED_EXISTING
            }
        }
    }

    /**
     * Signal's policy: guard what we send, never refuse what we are sent.
     *
     * The asymmetry is the point, and it runs the opposite way to intuition. **Sending** to a
     * changed key is the dangerous direction -- that is where a message could go to somebody
     * who is not who the user thinks -- so a changed key is recorded untrusted and the send
     * stops at this check. **Receiving** is unconditionally trusted, because refusing protects
     * nothing: the message was encrypted to us, reading it tells us who it is really from, and
     * the safety number shown afterwards is what lets the user judge it.
     *
     * ⚠ This used to return false on a changed key when receiving, described as signal-cli's
     * policy. It is signal-cli's, but signal-cli is a shell where an operator then runs
     * `trust`; there is no such step here. The effect was that a contact who reinstalled
     * Signal or got a new phone became **permanently unreachable**: their next message throws
     * an untrusted-identity error, the retained envelope is retried and fails identically for
     * ever, and nothing in the app could accept the new key, because accepting only ever
     * re-accepted the key already stored. A conversation that could never recover.
     *
     * See `SignalBaseIdentityKeyStore.isTrustedIdentity` in Signal Android, which is two lines
     * for exactly this reason.
     */
    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction
    ): Boolean = db.lock.withLockReentrant {
        // ⚠ Ourselves first, and never waved through. Signal's own store checks this before
        // anything else: a key claiming to be this account must be **this account's key**.
        // Reading what somebody else sent is always allowed, and that rule applied to our own
        // address would accept a message encrypted to an identity that is not ours -- which is
        // what somebody impersonating the account's own devices would send. The rest of the
        // receive path already refuses a sync message from anyone but us; this refuses the
        // key underneath it.
        val credentials = SignalAccountStore(db).credentials()
        val isSelf = listOfNotNull(credentials.aci, credentials.pni, credentials.e164)
            .any { it.isNotBlank() && it == address.name }
        if (isSelf) {
            return@withLockReentrant runCatching {
                identityKeyPair.publicKey == identityKey
            }.getOrDefault(false)
        }

        // Reading what somebody sent us is always allowed. libsignal calls saveIdentity next,
        // which records the new key and marks it untrusted, so the *next send* still stops
        // here and the user still gets told the safety number changed.
        if (direction == IdentityKeyStore.Direction.RECEIVING) return@withLockReentrant true

        // ⚠ Read-only, which it was not. This used to write the candidate key before deciding
        // about it: a first sighting was trusted and stored from inside a *check*, and a
        // changed key **overwrote the stored record with the key being questioned** -- so the
        // row afterwards held the new key, and accepting the safety number later accepted
        // whatever had just been presented rather than anything the user had seen.
        //
        // Signal's `isTrustedIdentity` and `isTrustedForSending` write nothing at all.
        // `saveIdentity` is the only thing that stores an identity, and libsignal calls it
        // separately; making the check store things gave this store two writers disagreeing
        // about which key was current.
        val known = loadIdentity(address.name)
            ?: return@withLockReentrant true
        if (known.key != identityKey) return@withLockReentrant false
        known.trustLevel > UNTRUSTED
    }

    /** Whether an address is one of this account's own identifiers. */
    private fun isSelfAddress(name: String): Boolean {
        val credentials = SignalAccountStore(db).credentials()
        return listOfNotNull(credentials.aci, credentials.pni, credentials.e164)
            .any { it.isNotBlank() && it == name }
    }

    /**
     * Archives the sessions with this person's **other** devices.
     *
     * The session with the address itself is left to libsignal, which starts a fresh one
     * against the new identity. The siblings are the ones nothing else would touch.
     *
     * ⚠ Every other device, the primary included. This read `getSubDeviceSessions`, whose SQL
     * excludes device 1 -- correctly, because a *sub*-device is by definition not the primary
     * -- so when the identity that changed belonged to a linked device, the primary's session
     * survived and went on encrypting to an identity this phone had just stopped trusting.
     * Signal asks `getAllFor` here and excludes only the address's own device id.
     */
    private fun archiveSiblingSessions(address: SignalProtocolAddress) {
        val sessions = SignalSessionStore(db, accountIdType)
        runCatching {
            sessions.deviceIdsFor(address.name)
                .filter { it != address.deviceId }
                .forEach { deviceId ->
                    val sibling = SignalProtocolAddress(address.name, deviceId)
                    val record = sessions.loadSession(sibling)
                    record.archiveCurrentState()
                    sessions.storeSession(sibling, record)
                }
        }.onFailure { Timber.w(it, "signal store: could not archive the sibling sessions") }
    }

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
        db.lock.withLockReentrant { loadIdentityKey(address.name) }

    // --- storage ---------------------------------------------------------------------------

    private class Known(val key: IdentityKey, val trustLevel: Int)

    /**
     * What is known about a peer's key: the safety number to read aloud, and whether the key
     * is still the one that was accepted.
     *
     * @return null when nobody has ever messaged this address, which is not the same as a
     *   changed key and must not be shown as one.
     */
    fun identityFor(address: String, selfServiceId: ServiceId): Identity? = db.lock.withLockReentrant {
        val known = loadIdentity(address) ?: return@withLockReentrant null
        val peer = ServiceId.parseOrNull(address) ?: return@withLockReentrant null
        val mine = identityKeyPair.publicKey

        // Version 2, service-id bytes, 5200 iterations -- the same numbers Signal's own
        // clients use. Any of the three differing produces a number that is stable, plausible
        // and will not match what the other person is reading off their screen, which defeats
        // the entire purpose of comparing them.
        val fingerprint = NumericFingerprintGenerator(5200).createFor(
            2,
            selfServiceId.toByteArray(), mine,
            peer.toByteArray(), known.key
        )
        Identity(fingerprint.displayableFingerprint.displayText, known.trustLevel)
    }

    /**
     * Accepts a peer's current key, so messages can be sent to them again.
     *
     * Only ever called because a person looked at a changed safety number and said yes. It
     * records TRUSTED_UNVERIFIED rather than TRUSTED_VERIFIED: they have chosen to proceed,
     * which is not the same as having compared the number with the person in front of them,
     * and claiming the stronger of the two would be the app putting words in their mouth.
     *
     * @return false if there is no key stored for the address, so a caller cannot report
     *   success for something that did not happen.
     */
    fun acceptIdentity(address: String): Boolean = db.lock.withLockReentrant {
        val known = loadIdentity(address) ?: return@withLockReentrant false
        insertIdentity(address, known.key, TRUSTED_UNVERIFIED)
        Timber.i("signal store: accepted a changed identity for a peer")
        true
    }

    /**
     * Records what the account has decided about somebody's safety number elsewhere.
     *
     * Verifying is a thing a person does once, in the room, by comparing numbers. That
     * decision belongs to the account rather than to the device it was made on, so a linked
     * device that ignores this shows every one of those people as unverified and quietly
     * throws away work somebody did carefully.
     *
     * ⚠ **Only when the key matches.** A verification is a statement about one specific key;
     * applied to a different one it would mark as verified a key nobody has ever checked,
     * which is worse than showing nothing. A mismatch means this device has since seen a
     * change the verifying device had not, and the right answer is to leave it alone.
     *
     * @return false where there is no key here or it is not the key that was verified.
     */
    fun setVerified(address: String, verifiedKey: IdentityKey, verified: Boolean): Boolean =
        db.lock.withLockReentrant {
            val known = loadIdentity(address)

            // ⚠ The two directions are not symmetrical, and treating them as one was the bug.
            //
            // Verifying **adopts** the key it names. `IdentityUtil.processVerifiedMessage`
            // calls `saveIdentity` with the message's key and *then* marks it verified, and it
            // does so precisely when there is no record, or the key on file is a different
            // one, or it is not already verified. That is the ordinary case, not the strange
            // one: somebody's safety number changes, the owner re-verifies it on another
            // device, and this is how that reaches here. Refusing it -- which is what happened
            // -- meant the flow that matters never landed and this phone stayed out of step
            // with every other client on the account.
            if (verified) {
                if (known != null && known.key == verifiedKey &&
                    known.trustLevel == TRUSTED_VERIFIED
                ) {
                    return@withLockReentrant false
                }
                insertIdentity(address, verifiedKey, TRUSTED_VERIFIED)
                return@withLockReentrant true
            }

            // Un-verifying does *not* adopt anything. Upstream requires a record, a key that
            // matches, and a status that is not already default -- an instruction to stop
            // trusting a key this device has never held is about nothing.
            if (known == null) {
                Timber.w("signal identity: asked to un-verify somebody with nothing on file")
                return@withLockReentrant false
            }
            if (known.key != verifiedKey) {
                Timber.w("signal identity: an un-verification named a key this phone does not hold")
                return@withLockReentrant false
            }
            if (known.trustLevel == TRUSTED_UNVERIFIED) return@withLockReentrant false

            // Not UNTRUSTED for the un-verified case. Signal has three states and this store
            // has three levels, but they are not the same three: "explicitly not verified" is
            // a person you still talk to, where UNTRUSTED here stops messages going out. The
            // honest mapping is the one that does not invent a block nobody asked for.
            insertIdentity(address, known.key, TRUSTED_UNVERIFIED)
            true
        }

    /** What the account's own records say about a safety number. See [adoptIdentity]. */
    enum class AdoptedState { Verified, Unverified, Default }

    /**
     * Takes the key the account itself already holds for somebody as this device's own.
     *
     * Written only where nothing is on file. A key already here came from a real session or a
     * real verification, and a storage record -- which can be older than both -- must not
     * quietly replace it; that is the same overwrite the receive path deliberately refuses.
     *
     * What it is for is the gap before any of that: on a freshly linked device every contact
     * is a first sighting, and a first sighting is trusted on faith. Starting from the
     * account's own record closes that window for everybody it knows about.
     */
    fun adoptIdentity(address: String, key: IdentityKey, state: AdoptedState): Boolean =
        db.lock.withLockReentrant {
            // ⚠ Three states, and UNVERIFIED is not DEFAULT.
            //
            // This took a Boolean, so "the owner explicitly marked this unverified" arrived
            // looking exactly like "nothing has been said about this one" -- and those have
            // opposite meanings. Upstream's `isTrustedForSending` returns false on UNVERIFIED,
            // which is what UNTRUSTED does here, so the mapping is one for one:
            // VERIFIED -> TRUSTED_VERIFIED, UNVERIFIED -> UNTRUSTED, DEFAULT ->
            // TRUSTED_UNVERIFIED.
            //
            // ⚠ Not to be confused with an un-verification arriving by `SyncMessage.Verified`,
            // which upstream writes as DEFAULT and not UNVERIFIED -- see the note in
            // [verifyIdentity]. Same word, two different states, and only the storage record
            // carries the blocking one.
            val wanted = when (state) {
                AdoptedState.Verified -> TRUSTED_VERIFIED
                AdoptedState.Unverified -> UNTRUSTED
                AdoptedState.Default -> TRUSTED_UNVERIFIED
            }
            val known = loadIdentity(address)

            // ⚠ Authoritative, not a first-sighting seed. This wrote only where nothing was on
            // file, so any existing row -- however stale -- made the account's own record a
            // no-op, and a key or a verification agreed by the account's other devices never
            // reached this one.
            //
            // Upstream's `IdentityTable.updateIdentityAfterSync` rewrites whenever the key or
            // the verified status differs, and only then. The record is not a stranger's: it
            // is the account's own, encrypted under the account's storage key and written by
            // its own devices, which is the same authority as the primary this device already
            // obeys for its contacts, its blocked list and its settings.
            if (known != null && known.key == key && known.trustLevel == wanted) {
                return@withLockReentrant false
            }
            if (known != null && known.key != key) {
                // Said out loud. A replaced key is a changed safety number however it arrived,
                // and upstream marks an identity update at exactly this point.
                Timber.w("signal identity: the account's records replaced a key this phone held")
            }
            insertIdentity(address, key, wanted)
            true
        }

    data class Identity(val safetyNumber: String, val trustLevel: Int)

    private fun loadIdentity(address: String): Known? =
        db.readableDatabase.rawQuery(
            "SELECT identity_key, trust_level FROM identity WHERE address = ?",
            arrayOf(address)
        ).use { c ->
            if (c.moveToFirst()) Known(IdentityKey(c.getBlob(0)), c.getInt(1)) else null
        }

    private fun loadIdentityKey(address: String): IdentityKey? = loadIdentity(address)?.key

    /**
     * Upsert on `address`, which is UNIQUE and deliberately not partitioned by account id
     * type: a peer has one identity key, not one per local service id.
     */
    private fun insertIdentity(address: String, key: IdentityKey, trustLevel: Int) {
        db.writableDatabase.execSQL(
            """
            INSERT INTO identity (address, identity_key, added_timestamp, trust_level)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(address) DO UPDATE SET
              identity_key = excluded.identity_key,
              added_timestamp = excluded.added_timestamp,
              trust_level = excluded.trust_level
            """.trimIndent(),
            arrayOf(address, key.serialize(), System.currentTimeMillis(), trustLevel)
        )
    }

    private inline fun <T> java.util.concurrent.locks.ReentrantLock.withLockReentrant(body: () -> T): T {
        // As `lock()`; a wait is told to this thread's send, if it is one. See [SendTimings].
        SendTimings.lockStore(this)
        try {
            return body()
        } finally {
            unlock()
        }
    }

    companion object {
        // Ordinals of signal-cli's TrustLevel enum, and they are stored, so they cannot drift.
        const val UNTRUSTED = 0
        const val TRUSTED_UNVERIFIED = 1
        const val TRUSTED_VERIFIED = 2
    }
}
