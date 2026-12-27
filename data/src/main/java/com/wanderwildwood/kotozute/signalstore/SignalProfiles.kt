package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.ProfileNameFailure
import kotlinx.coroutines.runBlocking
import org.signal.core.models.ServiceId
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.network.NetworkResult
import org.whispersystems.signalservice.api.crypto.ProfileCipher
import org.signal.network.crypto.SealedSenderAccess
import timber.log.Timber

/**
 * Fetches and decrypts profiles, which is where a person's name actually lives.
 *
 * The contacts sync carries a `name` field, and on a modern account it is empty: clients have
 * largely stopped filling it and put the name in the profile instead. So the sync is what
 * supplies the profile *keys*, and this is what turns them into names.
 *
 * The server never sees any of it. A profile is stored encrypted under a key held only by the
 * people it has been shared with, which is why a linked device cannot simply ask for a name,
 * and why the key has to come from the primary first.
 */
internal class SignalProfiles(
    private val connection: SignalConnection,
    private val contacts: SignalContactStore,
    /**
     * This account's own identity and profile key, for [setOwnName].
     *
     * Only the write needs it. Reading somebody else's profile is done with *their* key, and
     * this class asked for nothing about itself until an account registered here had to write
     * a profile of its own.
     */
    private val accounts: SignalAccountStore,
    /**
     * Told when somebody this account already had a name for now has a different one.
     *
     * Not when a name is learned for the first time -- see [noteworthyNameChange].
     */
    private val onNameChanged: (aci: String, from: String, to: String) -> Unit = { _, _, _ -> }
) {

    /**
     * The same sealed sender access a message would be sent with.
     *
     * A profile read is a request *about* somebody, and sent authenticated it names both
     * parties to the server: this account, and the person it is asking after. Doing that for
     * every name lookup hands over an attributable running record of who this account knows --
     * and [refreshMissingNames] fires up to twenty-five of them after every received batch.
     *
     * Signal attaches the recipient's sealed sender access to profile reads for exactly this
     * reason (`RetrieveProfileJob` and `ProfileUtil`, both via
     * `SealedSenderAccessUtil.getSealedSenderAccessFor`), which sends them over the
     * unauthenticated socket instead.
     */
    private val sealedSender = SealedSender(connection, contacts)

    /**
     * Fills in names for every contact that has a profile key and no name yet.
     *
     * @return how many names were learned.
     */
    fun refreshMissingNames(): Int {
        // Nameless people first, then whoever has gone longest without being looked at.
        // Bounded per pass: each is a round trip and this runs after a received batch.
        // ⚠ Nothing at all while the server has told us to wait. This pass runs after every
        // received batch and asks for up to twenty-five profiles; carrying on through a rate
        // limit meant twenty-five more doomed requests each time, which deepens the limit,
        // advances nobody, and throws away the one useful thing the server said -- how long to
        // wait. Signal stops the whole batch on a 429 and backs off for exactly that long
        // (`ProfileRepository` raises `RateLimitException` with the retry-after, and
        // `RetrieveProfileJob` turns it into `RetryLaterException(retryAfter)`).
        val waitUntil = rateLimitedUntil
        if (System.currentTimeMillis() < waitUntil) {
            Timber.i(
                "signal profile: rate limited for another %d s; not asking",
                (waitUntil - System.currentTimeMillis()) / 1000
            )
            return 0
        }

        val now = System.currentTimeMillis()
        val staleBefore = now - PROFILE_MAX_AGE_MS
        val namelessBefore = now - NAMELESS_RETRY_MS
        val pending = contacts.needingProfile(staleBefore, namelessBefore, PROFILES_PER_PASS)
        if (pending.isEmpty()) return 0
        return fetchNames(pending)
    }

    /**
     * Asks now for these people's profiles, because somebody just opened a conversation with
     * them (or, for a group, with people in it who have no name here).
     *
     * Signal does the same when a conversation opens (`ConversationViewModel` ->
     * `RetrieveProfileJob.enqueue(id, skipDebounce = false)`), and its only wait there is
     * five minutes since the last fetch (`PROFILE_FETCH_DEBOUNCE_TIME`). So this skips the
     * six-hour wait [refreshMissingNames] keeps for nameless people -- that wait is there so
     * an unattended pass after every batch does not spend itself on the same few; an opened
     * conversation is one person asking about one person -- and keeps upstream's five
     * minutes, so going in and out of a thread does not become a request each time. A rate
     * limit is still obeyed.
     *
     * [serviceIds] may be either kind; a phone-number identity paired with an account id is
     * asked for by the account id, as the batch pass does (`COALESCE(aci, pni)`). Only people
     * whose profile key is held can be named, and nobody else is asked.
     *
     * @return how many names were learned.
     */
    fun refreshNamesFor(serviceIds: Collection<String>): Int {
        if (System.currentTimeMillis() < rateLimitedUntil) return 0
        val now = System.currentTimeMillis()
        val pending = serviceIds
            .asSequence()
            .filter { it.isNotBlank() }
            .map { id ->
                if (id.startsWith(PNI_PREFIX)) runCatching { contacts.aciForPni(id) }.getOrNull() ?: id else id
            }
            .distinct()
            .mapNotNull { id ->
                val key = runCatching { contacts.profileKeyFor(id) }.getOrNull() ?: return@mapNotNull null
                val last = runCatching { contacts.lastProfileFetchFor(id) }.getOrNull() ?: 0L
                if (!openFetchDue(last, now)) return@mapNotNull null
                id to key
            }
            .take(PROFILES_PER_PASS)
            .toList()
        if (pending.isEmpty()) return 0
        return fetchNames(pending)
    }

    /**
     * Whether every device of this person's shows a private reply to a group message.
     *
     * Upstream keeps the answer from the last profile it fetched and refuses the reply when it
     * is not yes (`ConversationFragment.handleReplyPrivately`). It is asked for as it is needed
     * here, so somebody who has just updated is not told no until their profile comes round.
     *
     * @return null when it could not be found out: no connection, or no profile key for them.
     */
    fun showsPrivateReplies(serviceId: String): Boolean? = asks(serviceId) { it.replyPrivately }

    /**
     * Whether their Signal deletes a group's messages when an administrator asks it to: the
     * `adminRemoveAndDelete` capability, asked as [showsPrivateReplies] is and with the same null.
     */
    fun deletesGroupMessages(serviceId: String): Boolean? = asks(serviceId) { it.adminRemoveAndDelete }

    private fun asks(serviceId: String, capability: (Profile) -> Boolean): Boolean? {
        if (System.currentTimeMillis() < rateLimitedUntil) return null
        val who = ServiceId.ACI.parseOrNull(serviceId) ?: return null
        val key = runCatching { contacts.profileKeyFor(serviceId) }.getOrNull() ?: return null
        return try {
            fetch(who, ProfileKey(key), sealedSender.accessFor(serviceId))?.let(capability)
        } catch (e: NotFound) {
            false
        } catch (e: RateLimited) {
            rateLimitedUntil = System.currentTimeMillis() + e.waitMs
            null
        } catch (t: Throwable) {
            Timber.w(t, "signal profile: could not ask what their Signal can do")
            null
        }
    }

    /** One pass over [pending] (service id to profile key); see [refreshMissingNames]. */
    private fun fetchNames(pending: List<Pair<String, ByteArray>>): Int {
        val changed = mutableListOf<Triple<String, String, String>>()
        val learned = mutableListOf<SignalContactStore.Contact>()
        var limited: RateLimited? = null

        for ((aci, keyBytes) in pending) {
            // ⚠ Any service id, not only an account id. The query already offers people known
            // by their phone-number identity -- 76 of them on one real account -- and this
            // threw every one away by insisting on an ACI. Signal does not: `RetrieveProfileJob`
            // builds its requests with `recipient.requireServiceId()`, whichever kind it is.
            //
            // The fetch differs by kind, which is the reason this needs saying rather than a
            // one-word change. A *versioned* profile is keyed by account id and the library
            // will not take anything else. An *unversioned* one takes any service id, and its
            // name is encrypted with the same profile key -- so somebody known only by a
            // phone-number identity, whose key arrived from a group or a message, can still be
            // named. Without a key neither call yields a name, and those are the rows that
            // stay unnamed.
            val serviceId = ServiceId.parseOrNull(aci) ?: continue
            val key = ProfileKey(keyBytes)
            val profile = try {
                fetch(serviceId, key, sealedSender.accessFor(aci))
            } catch (e: NotFound) {
                // Asked, and the server has nothing for them -- most often somebody who has left
                // Signal. Noted as fetched, as upstream does since 0f1b09ce47
                // (`markProfilesFetched(successIds + response.unregistered)`): without it they
                // stayed at the front of every pass, asked again after every batch, spending the
                // budget on an answer that does not change.
                runCatching { contacts.markProfileFetched(aci) }
                    .onFailure { Timber.w(it, "signal profile: could not note the fetch") }
                null
            } catch (e: RateLimited) {
                // Terminal for the whole pass, not for this one contact: the limit is on the
                // account, so the next twenty-four requests would be refused too. Whatever was
                // already learned is kept, as upstream keeps its successes.
                limited = e
                break
            } catch (t: Throwable) {
                Timber.w(t, "signal profile: could not fetch for a contact")
                null
            } ?: continue

            // Whether they accept sealed sender, said by them rather than inferred from how a
            // send happened to go. This is the authoritative answer and the cheapest one: the
            // profile is already being fetched, and the verifier in it is exactly the field
            // that settles it. Without this the only source was trial and error, which costs
            // a wasted round trip per person and cannot tell "refused" from "we guessed".
            contacts.setSealedSenderMode(aci, sealedSenderMode(key, profile))

            // Asked, whatever came back. Without this the same people are asked again on every
            // batch and the per-pass budget never reaches anybody else.
            runCatching { contacts.setAbout(aci, profile.about) }
            runCatching { contacts.markProfileFetched(aci) }
                .onFailure { Timber.w(it, "signal profile: could not note the fetch") }

            profile.name?.let {
                // ⚠ Read before the write, because afterwards there is nothing left saying
                // what the name used to be. A contact's displayed name changing under the
                // reader is exactly how somebody gets mistaken for somebody else, and Signal
                // treats it as worth a permanent row in the conversation
                // (`RetrieveProfileJob` -> `insertProfileNameChangeMessages`).
                //
                // ⚠ Measured against the last *profile* name, never the name they are shown
                // by. For anybody in the address book those differ for good, and comparing
                // the two announced "X is now called Y" once a day for every saved contact.
                // Signal compares `recipient.profileName` for the same reason.
                val held = runCatching { contacts.profileNameFor(aci) }.getOrNull()
                val shown = runCatching { contacts.nameFor(aci) }.getOrNull()
                if (noteworthyNameChange(held, it)) {
                    // Old profile name to new, as Signal words it: "Mum is now called Anna B"
                    // would read as if Mum had been the name they chose.
                    changed += Triple(aci, held.orEmpty(), it)
                }
                learned += SignalContactStore.Contact(
                    serviceId = aci,
                    e164 = null,
                    name = it.takeIf { _ -> profileNameIsShown(shown, held) },
                    profileName = it
                )
            }
        }

        if (learned.isNotEmpty()) contacts.store(learned)
        // After the write, so a note never claims a change the store did not take.
        changed.forEach { (aci, from, to) ->
            runCatching { onNameChanged(aci, from, to) }
                .onFailure {
                    // The name itself is already stored; this is only the note in the
                    // conversation saying it changed. Losing the note loses a line of history,
                    // never the name, and nothing downstream reads it.
                    Timber.w(it, "signal profile: could not note a name change; the name itself is kept")
                }
        }

        limited?.let { e ->
            rateLimitedUntil = System.currentTimeMillis() + e.waitMs
            Timber.w(
                "signal profile: the server is rate limiting us; waiting %d s before asking again",
                e.waitMs / 1000
            )
        }

        Timber.i("signal profile: learned %d of %d names", learned.size, pending.size)
        return learned.size
    }

    /**
     * The server has refused for now, and said for how long.
     *
     * Carried as an exception because it has to stop the pass from inside the fetch, and
     * because a 429 is not this contact's answer -- it is the account's, and every remaining
     * request in the pass would get the same one.
     */
    private class RateLimited(val waitMs: Long) : Exception("rate limited")

    /** The server has no profile for this person: a 404, settled rather than failed. */
    private class NotFound : Exception("no profile")

    /** A fetched profile, as much of it as this app uses. */
    private data class Profile(
        val name: String?,
        /** Their About with its emoji first, as Signal shows it; null for none. */
        val about: String? = null,
        /** The proof that they accept sealed sender, or null when they do not offer one. */
        val unidentifiedAccessVerifier: String?,
        /** They accept it from anybody, key or no key. */
        val unrestricted: Boolean,
        /** Their Signal shows a private reply to a group message; see [showsPrivateReplies]. */
        val replyPrivately: Boolean = false,
        /** Their Signal deletes a group's messages when asked; see [deletesGroupMessages]. */
        val adminRemoveAndDelete: Boolean = false
    )

    /**
     * Signal's `deriveUnidentifiedAccessMode`, unchanged.
     *
     * The verifier is the deciding field in every branch: an account that offers none is not
     * accepting sealed sender at all, and one that offers a verifier our key cannot check is
     * one whose key we no longer hold.
     */
    private fun sealedSenderMode(profileKey: ProfileKey, profile: Profile): Int {
        val verifier = profile.unidentifiedAccessVerifier ?: return SEALED_SENDER_DISABLED
        if (profile.unrestricted) return SEALED_SENDER_UNRESTRICTED
        val verified = runCatching {
            ProfileCipher(profileKey).verifyUnidentifiedAccess(
                android.util.Base64.decode(verifier, android.util.Base64.DEFAULT)
            )
        }.getOrDefault(false)
        return if (verified) SEALED_SENDER_ENABLED else SEALED_SENDER_DISABLED
    }

    /**
     * Writes this account's own profile name to the server.
     *
     * Needed only by a phone that **registered** its own account. A linked device inherits a
     * profile that the primary already wrote, and has no business replacing it; a registered
     * account has no profile at all until this runs, and a Signal account with no profile name
     * shows up to everybody it writes to as an unnamed service id. That is not a cosmetic
     * gap -- it is how a correspondent decides whether they are talking to who they think.
     *
     * The name is encrypted here, under this account's own profile key, exactly as a read
     * decrypts one: the server stores a blob and never learns the name. [ProfileNames.serialize]
     * makes the one field out of the two parts, so the write and the read in [fetch] agree
     * about the separator.
     *
     * ⚠ The avatar is `unchanged(false)`, which reads oddly and is right: this app cannot set
     * an avatar, and `unchanged(true)` would claim one exists. `AvatarUploadParams` documents
     * that pairing itself.
     *
     * ⚠ `phoneNumberSharing` is **false**, which is Signal's default and not a choice made
     * here. Upstream's `isPhoneNumberSharingEnabled` maps both `DEFAULT` and `NOBODY` to
     * false, so a new account shares its number with nobody until somebody says otherwise.
     * Sending true would publish this account's phone number to everyone it messages, as a
     * side effect of setting a name.
     *
     * @return null on success, or why not, for the screen to word.
     */
    fun setOwnName(given: String, family: String): ProfileNameFailure? {
        val credentials = runCatching { accounts.credentials() }.getOrNull()
            ?: return ProfileNameFailure.NoAccount
        val aci = ServiceId.ACI.parseOrNull(credentials.aci)
            ?: return ProfileNameFailure.NoServiceId
        val rawKey = accounts.profileKey()
            ?: return ProfileNameFailure.NoProfileKey
        val profileKey = runCatching { ProfileKey(rawKey) }.getOrNull()
            ?: return ProfileNameFailure.ProfileKeyUnreadable

        val serialized = ProfileNames.serialize(given, family)
        if (serialized.isEmpty()) return ProfileNameFailure.NoGivenName

        val result = connection.profiles.setVersionedProfile(
            aci,
            profileKey,
            serialized,
            // ⚠ **Empty strings, not nulls, and the difference is a crash.**
            // `ProfileApi.setVersionedProfile` null-defaults the *value* it encrypts
            // (`about ?: ""`) but hands the **raw nullable** to
            // `ProfileCipher.getTargetAboutLength`, which dereferences it without a check
            // (`ProfileCipher.java:214`). So a null `about` throws NullPointerException from
            // inside the library, at the one call that sets this account's name.
            //
            // This app has no "about" and no status emoji, and empty is how it says so.
            "",
            "",
            null,
            org.whispersystems.signalservice.api.profiles.AvatarUploadParams.unchanged(false),
            emptyList(),
            false
        )

        return if (result is NetworkResult.Success) {
            // The fact, not the name: this log is read on a phone somebody else may be holding.
            Timber.i("signal profile: this account's own name is now set")
            null
        } else {
            Timber.w("signal profile: could not set this account's name: %s", result)
            ProfileNameFailure.Refused("$result")
        }
    }

    /** A profile's About and emoji, decrypted, emoji first; null when there is neither. */
    private fun aboutOf(
        cipher: ProfileCipher,
        profile: org.whispersystems.signalservice.api.profiles.SignalServiceProfile
    ): String? {
        fun read(field: String?) = field?.let {
            runCatching { cipher.decryptString(android.util.Base64.decode(it, android.util.Base64.DEFAULT)) }.getOrNull()
        }?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(read(profile.aboutEmoji), read(profile.about)).joinToString(" ").takeIf { it.isNotEmpty() }
    }

    /**
     * Sets this account's About, and keeps everything else the profile says.
     *
     * The profile is written whole -- name, About, payments address, avatar, badges and
     * whether the number is shared all go in one request -- so each is read back from the
     * profile as it stands and passed through unchanged, as Signal Desktop does when a linked
     * device edits it. Anything that cannot be read stops the write rather than being guessed:
     * a guess would overwrite the account's own choice on every device.
     */
    fun setOwnAbout(about: String, emoji: String): ProfileNameFailure? =
        rewriteOwn(about = about, emoji = emoji, sharing = null, what = "About")

    /**
     * Whether this account's profile gives its number to whoever can read the profile:
     * upstream's `phoneNumberSharing`, written by `ProfileUploadJob` from "who can see my
     * number". Everything else the profile says is kept.
     */
    fun setOwnNumberSharing(share: Boolean): ProfileNameFailure? =
        rewriteOwn(about = null, emoji = null, sharing = share, what = "number sharing")

    /** The profile written back as it stands, with only what is non-null changed. */
    private fun rewriteOwn(about: String?, emoji: String?, sharing: Boolean?, what: String): ProfileNameFailure? {
        val credentials = runCatching { accounts.credentials() }.getOrNull()
            ?: return ProfileNameFailure.NoAccount
        val aci = ServiceId.ACI.parseOrNull(credentials.aci)
            ?: return ProfileNameFailure.NoServiceId
        val rawKey = accounts.profileKey() ?: return ProfileNameFailure.NoProfileKey
        val profileKey = runCatching { ProfileKey(rawKey) }.getOrNull()
            ?: return ProfileNameFailure.ProfileKeyUnreadable
        val own = runBlocking { connection.profiles.getVersionedProfile(aci, profileKey, null) }
        if (own !is NetworkResult.Success) return ProfileNameFailure.Refused("could not read this account's profile: $own")
        val profile = own.result
        val cipher = ProfileCipher(profileKey)
        fun bytes(field: String?) = field?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
        val name = runCatching { bytes(profile.name)?.let { String(cipher.decrypt(it)) } }.getOrNull()
            ?.trimEnd('\u0000')
            ?: return ProfileNameFailure.Refused("this account's name could not be read")
        val payments = profile.paymentAddress?.let { encrypted ->
            runCatching {
                org.whispersystems.signalservice.internal.push.PaymentAddress.ADAPTER.decode(cipher.decryptWithLength(encrypted))
            }.getOrNull() ?: return ProfileNameFailure.Refused("the payments address could not be read")
        }
        val sharingNow = sharing ?: when (val field = profile.phoneNumberSharing) {
            null -> false
            else -> runCatching { cipher.decryptBoolean(bytes(field)).orElse(null) }.getOrNull()
                ?: return ProfileNameFailure.Refused("the number-sharing setting could not be read")
        }
        // A field there but unreadable stops the write: writing it back empty would erase it.
        fun text(field: String?): String? = if (field == null) "" else runCatching { cipher.decryptString(bytes(field)) }.getOrNull()
        val aboutNow = about ?: text(profile.about) ?: return ProfileNameFailure.Refused("the About could not be read")
        val emojiNow = emoji ?: text(profile.aboutEmoji) ?: return ProfileNameFailure.Refused("the About emoji could not be read")
        val badges = profile.badges.orEmpty().filter { it.visible }.map { it.id }
        val result = connection.profiles.setVersionedProfile(
            aci, profileKey, name, aboutNow, emojiNow, payments,
            org.whispersystems.signalservice.api.profiles.AvatarUploadParams.unchanged(profile.avatar != null),
            badges, sharingNow
        )
        return if (result is NetworkResult.Success) {
            Timber.i("signal profile: this account's %s is set", what)
            null
        } else {
            Timber.w("signal profile: could not set this account's %s: %s", what, result)
            ProfileNameFailure.Refused("$result")
        }
    }

    /**
     * @param access the recipient's sealed sender access, or null to ask authenticated.
     */
    private fun fetch(
        serviceId: ServiceId,
        profileKey: ProfileKey,
        access: SealedSenderAccess?
    ): Profile? {
        // The API suspends, and this runs on a worker thread that owns itself, so blocking
        // here costs nothing and keeps every caller free of coroutines.
        //
        // ⚠ The third argument was a hard-coded null, which is not "no preference": the
        // library reads null as "use the authenticated socket" and sends the request as this
        // account. With an access it goes over the unauthenticated socket and falls back to
        // the authenticated one only on a 401 -- `ProfileApi.getVersionedProfile` and
        // `getUnversionedProfile` both branch on exactly that. So null here still works, and
        // costs the metadata of every name this app has ever looked up.
        val result = runBlocking {
            when (serviceId) {
                is ServiceId.ACI -> connection.profiles.getVersionedProfile(serviceId, profileKey, access)
                else -> connection.profiles.getUnversionedProfile(serviceId, access)
            }
        }
        if (result is NetworkResult.StatusCodeError && result.code == 429) {
            // The server's own answer for how long, when it gave one. Signal reads the same
            // `retry-after` header and waits exactly that long rather than guessing.
            val wait = result.retryAfter()?.inWholeMilliseconds ?: DEFAULT_RATE_LIMIT_WAIT_MS
            throw RateLimited(wait.coerceIn(MIN_RATE_LIMIT_WAIT_MS, MAX_RATE_LIMIT_WAIT_MS))
        }
        if (isNotFound(result)) throw NotFound()
        if (result !is NetworkResult.Success) {
            Timber.d("signal profile: %s", result)
            return null
        }
        val profile = result.result
        val cipher = ProfileCipher(profileKey)
        val decrypted = profile.name?.let { encrypted ->
            runCatching {
                String(cipher.decrypt(android.util.Base64.decode(encrypted, android.util.Base64.DEFAULT)))
            }.getOrNull()
        }
            // A profile with no readable name is still a profile, and what it says about
            // sealed sender is worth keeping. Returning null here threw that away.
            ?: return Profile(null, aboutOf(cipher, profile), profile.unidentifiedAccess, profile.unrestrictedUnidentifiedAccess, profile.capabilities?.replyPrivately == true, profile.capabilities?.adminRemoveAndDelete == true)

        // Given and family names are ONE field separated by a NUL byte, not by a space --
        // splitting on whitespace would break every name that contains one and would keep the
        // trailing padding the cipher leaves behind.
        val parts = decrypted.split(SEPARATOR).map { it.trim(PADDING) }
        val given = parts.getOrNull(0).orEmpty()
        val family = parts.getOrNull(1).orEmpty()
        // Not a plain given-then-family join: see [ProfileNames.joined], which puts a CJKV
        // name in the order its owner writes it.
        val name = ProfileNames.joined(given, family)
        return Profile(name, aboutOf(cipher, profile), profile.unidentifiedAccess, profile.unrestrictedUnidentifiedAccess, profile.capabilities?.replyPrivately == true, profile.capabilities?.adminRemoveAndDelete == true)
    }

    companion object {

        /**
         * Whether a name arriving is a *change* worth telling the reader about.
         *
         * Upstream's four conditions minus the two that cannot arise here
         * (`RetrieveProfileJob`: not blocked, not a group, not self, and
         * `localDisplayName.isNotEmpty()`): a profile fetch here is always about another
         * person, never a group and never this account.
         *
         * ⚠ **The first name ever learned is not a change.** Nearly every contact starts with
         * no name at all, so without that condition the first successful profile fetch would
         * write a "they changed their name" note into every conversation at once -- which is
         * both wrong and the kind of noise that teaches a reader to ignore the real one.
         *
         * A name going *away* is not a change either. An empty answer is the profile fetch
         * failing to say, not somebody choosing to be nameless, and the store keeps the old
         * one; saying "they changed their name to nothing" would describe our own gap as their
         * decision.
         */
        internal fun noteworthyNameChange(held: String?, arriving: String): Boolean =
            !held.isNullOrBlank() && arriving.isNotBlank() && held != arriving

        /**
         * Whether the name they are shown by is their profile's, so a new profile name
         * should replace it.
         *
         * Only when nothing else names them, or what names them is the old profile name.
         * A nickname or an address-book name outranks the profile in Signal's own order (see
         * `SignalStorageService.nameOf`), and a fetch writing over it is what made the
         * reader's contact show up under a name they had not given them.
         *
         * ⚠ With no profile name held yet -- every row, the first time after v36 -- a name
         * already shown is left alone: nothing says where it came from, and the safe guess
         * is that the reader chose it.
         */
        internal fun profileNameIsShown(shown: String?, heldProfile: String?): Boolean =
            shown.isNullOrBlank() || shown == heldProfile

        /**
         * How long a profile is believed before it is worth asking again.
         *
         * A name is not fixed -- people change what they call themselves -- and eligibility
         * used to be "has no name at all", so the first name ever learned was the last.
         *
         * One day, which is Signal's: `RetrieveProfileJob` refetches profiles whose last fetch
         * is older than `TimeUnit.DAYS.toMillis(1)`. This said seven, which was a number picked
         * here rather than taken from anywhere -- a contact who changed their name took a week
         * to update, against a day on their own phone.
         */
        private val PROFILE_MAX_AGE_MS = java.util.concurrent.TimeUnit.DAYS.toMillis(1)

        /**
         * How long somebody with no name waits before being asked again.
         *
         * Nameless people go first in every pass, so without a wait the same few -- a profile
         * with no readable name, somebody who has left Signal -- were asked after every single
         * batch and nobody behind them was reached. Six hours is upstream's wait for an
         * unregistered contact (`UNREGISTERED_PROFILE_FETCH_DEBOUNCE_TIME`, 0f1b09ce47).
         */
        internal val NAMELESS_RETRY_MS = java.util.concurrent.TimeUnit.HOURS.toMillis(6)

        /**
         * The only wait before asking again for somebody whose conversation was just opened:
         * upstream's `PROFILE_FETCH_DEBOUNCE_TIME`. See [refreshNamesFor].
         */
        internal val OPEN_FETCH_DEBOUNCE_MS = java.util.concurrent.TimeUnit.MINUTES.toMillis(5)

        /** Whether an opened conversation should ask again, [lastFetch] being when it last did. */
        internal fun openFetchDue(lastFetch: Long, now: Long): Boolean =
            lastFetch <= 0L || now - lastFetch >= OPEN_FETCH_DEBOUNCE_MS || lastFetch > now

        private const val PNI_PREFIX = "PNI:"

        /**
         * Whether the server's answer is that it has no profile for this person.
         *
         * A 404, which upstream counts among `response.unregistered` and marks as fetched.
         */
        internal fun isNotFound(result: NetworkResult<*>): Boolean =
            result is NetworkResult.StatusCodeError && result.code == 404

        /** At most this many round trips after any one batch. */
        private const val PROFILES_PER_PASS = 25

        /**
         * When the server will next take a profile request from us.
         *
         * ⚠ On the companion, not the instance, and that is deliberate: a [SignalProfiles] is
         * built fresh for every pass (`SignalStore` constructs one per received batch), so an
         * instance field would be forgotten immediately and the back-off would never happen.
         * The same lesson as the sender certificate cache.
         *
         * In memory only. A restart forgets it and asks once more, which costs one refusal and
         * is the right trade against persisting a wait that may already have elapsed.
         */
        @Volatile private var rateLimitedUntil = 0L

        /** When the server refuses without saying for how long. */
        private val DEFAULT_RATE_LIMIT_WAIT_MS = java.util.concurrent.TimeUnit.MINUTES.toMillis(5)

        /**
         * Bounds on what the server's `retry-after` is allowed to mean here.
         *
         * A header is not a promise: a missing or absurd value should not leave this account
         * unable to learn a name for a week, nor let it retry in a second and deepen the limit.
         */
        private val MIN_RATE_LIMIT_WAIT_MS = java.util.concurrent.TimeUnit.SECONDS.toMillis(30)
        private val MAX_RATE_LIMIT_WAIT_MS = java.util.concurrent.TimeUnit.HOURS.toMillis(12)

        /** The NUL that separates given from family name inside the encrypted blob. */
        private const val SEPARATOR = '\u0000'

        /** Profile fields are padded to a fixed length with the same byte. */
        private const val PADDING = '\u0000'
    }
}
