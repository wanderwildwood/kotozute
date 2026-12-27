package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.SignalRepository.FindOutcome
import com.wanderwildwood.kotozute.repository.SignalRepository.UsernameOutcome
import android.content.Context
import com.wanderwildwood.kotozute.common.util.extensions.versionCode
import com.wanderwildwood.kotozute.repository.SendFailure
import com.wanderwildwood.kotozute.repository.SendRefused
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.repository.SignalRepository.ContactsReport
import org.whispersystems.signalservice.api.SignalServiceDataStore
import timber.log.Timber
import org.whispersystems.signalservice.api.messages.multidevice.BlockedListMessage

/** How long a group's members are trusted for typing messages. See [SignalStore.sendTyping]. */
private const val TYPING_MEMBERS_FOR_MS = 5 * 60_000L

/**
 * The protocol store, assembled.
 *
 * One place that knows how the database is keyed and how the stores are wired, so that
 * everything above holds a [SignalStore] rather than a `SQLiteOpenHelper` and a passphrase.
 *
 * Opened lazily. Constructing this must not touch the keystore or the disk, because it is
 * built during startup on the main thread and the first open creates the database.
 */
class SignalStore(private val context: Context) {

    private val database: ProtocolDatabase by lazy {
        val key = ProtocolStoreKey.require(context)
        // Before the helper opens anything: moves an existing store to Signal's key derivation
        // once, with the checks described there, and says which way this file is to be opened.
        val fast = runCatching { ProtocolStoreKdf.prepare(context, ProtocolDatabase.NAME, key) }
            .onFailure { Timber.w(it, "signal store: could not prepare the key derivation switch") }
            .getOrDefault(false)
        ProtocolDatabase(context, key, fastKdf = fast)
    }

    /** The account: who this device is, and the counters that hand out key ids. */
    internal val account: SignalAccountStore by lazy { SignalAccountStore(database) }

    /**
     * The ACI/PNI pair the service layer is constructed with.
     *
     * Typed as the library's interface rather than the implementation: everything above this
     * module consumes it through the service layer, and nothing up there should be able to
     * reach a table.
     */
    val protocol: SignalServiceDataStore by lazy { SignalDataStore(database, account) }

    /**
     * This app's version code, for [KeptCopies]: a copy one build gave up on is tried again by
     * the next. Zero if the package manager will not say, which only costs one extra round.
     */
    private fun build(): Int = runCatching { context.versionCode }.getOrDefault(0)

    /**
     * What a sticker, a call, a group change, a poll and the rest are written as when they
     * become a message's words: from strings.xml, so a row is kept in the phone's language.
     */
    private fun placeholders(): ContentNormalizer.Placeholders {
        return ContentNormalizer.Placeholders(
            sticker = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_sticker),
            groupCall = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_group_call),
            groupCreated = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_group_created),
            groupUpdated = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_group_updated),
            poll = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_poll),
            pollEnded = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_poll_ended),
            contact = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_contact),
            contactCard = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_contact_card),
            payment = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_payment),
            gift = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_gift),
            unsupported = context.getString(com.wanderwildwood.kotozute.data.R.string.signal_event_unsupported)
        )
    }

    /**
     * Why the kept envelopes would not decrypt, most recent first.
     *
     * Distinct reasons only: ten copies of the same failure is one fact, and a screen that
     * repeats it ten times buries anything else.
     */
    fun undecryptableReasons(limit: Int = 3): List<String> = runCatching {
        withStoreLock(database) {
            database.readableDatabase.rawQuery(
                "SELECT DISTINCT failure FROM envelope WHERE failure IS NOT NULL ORDER BY _id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
            }
        }
    }.getOrDefault(emptyList())

    /**
     * The kept envelopes that would not decrypt, as (from our own other devices, from anybody
     * else). Processing failures are left out: those decrypted. See [UnreadLedger.keptIsOwn].
     */
    fun undecryptableSplit(): Pair<Int, Int> = withStoreLock(database) {
        val self = runCatching { account.credentials().aci }.getOrNull()
        var own = 0
        var others = 0
        database.readableDatabase.rawQuery(
            "SELECT serialized, retry_requested, retry_sender, retry_device FROM envelope " +
                "WHERE failure IS NOT NULL AND unprocessed IS NULL",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val source = runCatching {
                    SignalReceiver.senderOf(
                        org.whispersystems.signalservice.internal.push.Envelope.ADAPTER.decode(c.getBlob(0))
                    )
                }.getOrNull()
                val isOwn = UnreadLedger.keptIsOwn(
                    retryRequested = c.getInt(1) != 0,
                    retrySender = if (c.isNull(2)) null else c.getString(2),
                    retryDevice = if (c.isNull(3)) 0 else c.getInt(3),
                    envelopeSender = source,
                    selfAci = self
                )
                if (isOwn) own++ else others++
            }
        }
        own to others
    }

    /** Envelopes kept because they would not decrypt. See [SignalReceiver]. */
    fun undecryptableCount(): Int = withStoreLock(database) {
        database.readableDatabase.rawQuery("SELECT count(*) FROM envelope", null)
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** This device's own ACI, or null when it is not linked. Cheap enough to ask per thread. */
    fun selfAciOrNull(): String? = runCatching { account.credentials().aci }.getOrNull()

    /** Which device on the account this phone is. */
    fun deviceId(): Int = runCatching { account.credentials().deviceId }.getOrDefault(0)

    /** This account's own number, for the messages an export attributes to it. */
    fun selfNumberOrNull(): String? = runCatching { account.credentials().e164 }.getOrNull()

    /** True once this device has a device id and a password -- that is, once it is linked. */
    fun isLinked(): Boolean = ProtocolStoreKey.exists(context) && account.credentials().complete

    /**
     * Whoever holds this may read the socket. Nobody else may.
     *
     * A flag was not enough. Two readers arose from the ordering between `startStream()` and a
     * `syncNow()` that arrived in the same millisecond, and every attempt to guard it with a
     * boolean lost the race somewhere else -- because a boolean tested and then acted on is
     * two operations. This is one.
     *
     * Two threads calling readMessageBatch on one connection race for each message and the
     * loser's read fails; the library's own source warns about it. The visible symptom was a
     * reconnect every sixty seconds with healthy keepalives either side, which reads as a
     * flaky network and is not one.
     */
    private val socketReader = java.util.concurrent.locks.ReentrantLock()

    /**
     * Where to report the server refusing this device.
     *
     * Settable rather than a constructor parameter because the connection is built lazily and
     * lives for the process, while the thing that wants to know is the repository, which is
     * constructed around this store. Assigning it later is enough: nothing can be refused
     * before something has connected.
     */
    @Volatile
    var onRejected: (String) -> Unit = {}

    /**
     * Told whether the server says the account's primary has gone idle.
     *
     * Set the same way and for the same reason as [onRejected]. Not a refusal: it is the
     * warning that arrives *before* one, because a linked device whose primary stays idle is
     * eventually unlinked and everything on it goes with it.
     */
    @Volatile
    var onPrimaryIdle: (Boolean) -> Unit = {}

    /**
     * Told whether this phone is currently reaching for Signal.
     *
     * Set like [onRejected]. It exists so a screen can tell "not yet" from "not at all":
     * every launch begins disconnected, and saying only that sending cannot happen makes a
     * working phone look broken for the second before it connects.
     */
    @Volatile
    var onConnecting: (Boolean) -> Unit = {}

    /**
     * The connection to Signal, and the APIs on it. Built from the network configuration
     * passed in rather than reached for, because that configuration still lives a module up;
     * see the note on [linker].
     *
     * **One** for the whole process, shared by everything that needs the socket -- not one
     * per operation, which is what this was. Signal allows a single authenticated websocket
     * per device, so opening a second one does not add a connection: it displaces the first.
     * The symptom was a send knocking the receive loop off the air, the listen loop failing
     * with `Connection closed!` at the exact moment a message was sent and reconnecting on
     * its backoff -- so messages arrived late rather than not at all, and the cause looked
     * like a flaky network.
     */
    private val connectionLazy = lazy {
        SignalConnection(
            context,
            account,
            SignalNetworkConfig.USER_AGENT,
            onRejected = {
                val primary = runCatching { account.credentials().deviceId == SignalSessionStore.PRIMARY_DEVICE_ID }.getOrDefault(false)
                onRejected(com.wanderwildwood.kotozute.repository.SignalRefusal.forDevice(it, primary))
            },
            onPrimaryIdle = { onPrimaryIdle(it) },
            onConnecting = { onConnecting(it) }
        )
    }
    internal val connection: SignalConnection by connectionLazy

    /** See [SignalConnection.applyProxy]. A connection never made has nothing to move. */
    fun applyProxy() {
        if (connectionLazy.isInitialized()) connection.applyProxy()
    }

    /**
     * Publishes a batch of one-time pre keys for both identities.
     *
     * Not part of linking, because the registration request carries only a signed and a
     * last-resort key. Until this has run the device is reachable but on the degraded path,
     * every new session reusing the last-resort key.
     */
    fun uploadPreKeys(): String = runPreKeys(maintenanceOnly = false)

    /**
     * Replaces the repeated-use keys because a message would not open against them -- if they
     * are actually wrong, or it has been long enough. See [PreKeyUploader.rotateIfKeysAreWrong];
     * the gate is what stops anyone who can send traffic from driving rotations at will.
     */
    fun rotatePreKeysIfWrong(lastForcedAt: Long, onRotated: (Long) -> Unit): String {
        connection.connect()
        return try {
            PreKeyUploader(
                account,
                connection,
                { SignalPreKeyStore(database, it) },
                { SignalSignedPreKeyStore(database, it) },
                { SignalKyberPreKeyStore(database, it) }
            ).rotateIfKeysAreWrong(lastForcedAt, onRotated)
        } finally {
            // The socket is shared and long-lived; see runPreKeys.
        }
    }

    /**
     * Tops up and rotates the account's keys if either is owed. See [PreKeyUploader.maintain].
     *
     * Cheap when nothing is needed -- two count requests and no upload -- so it can run on the
     * ordinary sync schedule rather than needing one of its own.
     */
    fun maintainPreKeys(): String = runPreKeys(maintenanceOnly = true)

    /**
     * Tells the server what this device can do, once per run of the app.
     *
     * Capabilities were declared at linking and never again. They are not a fixed fact about
     * the account: they are a claim by *this build*, and the server hands them to everybody
     * who sends to us -- a peer that reads them decides on their strength whether to use a
     * newer message shape at all. So a device that gains an ability in an update goes on being
     * treated as though it had not, indefinitely, and one that had to withdraw a claim goes on
     * being sent things it cannot read.
     *
     * A linked device may not set the account's attributes -- that is the primary's -- so this
     * is the narrow endpoint Signal's own linked devices use, and only capabilities are sent.
     * Phone-number discoverability is deliberately left alone: it is the account owner's
     * privacy setting, this device does not read it, and refreshing it from a default would be
     * changing something nobody asked to change.
     *
     * Once per process, as `RefreshAttributesJob` does, because nothing changes between two
     * calls in the same run.
     */
    fun refreshCapabilities(): String {
        if (capabilitiesRefreshed) return "already done this run"
        connection.connect()
        // Whether this device actually holds the account's storage key, rather than a
        // hardcoded claim. Upstream asks `hasPin()` for the same reason.
        val result = connection.account.setCapabilities(
            SignalCapabilities.forRefresh(storage = storageKeyKnown())
        )
        return when (result) {
            is org.signal.libsignal.net.RequestResult.Success -> {
                capabilitiesRefreshed = true
                "capabilities refreshed"
            }
            else -> throw IllegalStateException("the server would not take our capabilities: $result")
        }
    }

    @Volatile
    private var capabilitiesRefreshed = false

    /**
     * Tells the server again whether this account's number finds it, as the account's own
     * record says: the part of upstream's weekly `RefreshAttributesJob` (040240c4d2) that is
     * safe from here. A number-privacy change made on another device is kept on the account's
     * record, and this is what brings the server into line with it.
     *
     * ⛔ Not the full account attributes a primary's job sends. Those carry the registration
     * lock, which goes up only while the lock is on; this app does not record whether it is,
     * and the server cannot be asked, so a full refresh could switch somebody's lock off.
     *
     * @return whether it was told.
     */
    fun refreshDiscoverability(): Boolean {
        val findable = privacy()?.findableByNumber ?: return false
        connection.connect()
        return connection.account.setPhoneNumberDiscoverability(findable) is
            org.signal.libsignal.net.RequestResult.Success
    }

    /**
     * Answers the server's proof-of-person challenge with a solved captcha, as upstream's
     * `RecaptchaProofActivity.handleToken` does: `RateLimitChallengeApi.submitCaptchaChallenge`
     * with the challenge token the 428 carried and the token the captcha page gave back.
     *
     * @return whether the server took it. Neither token is logged.
     */
    fun submitProofCaptcha(challenge: String, captcha: String): Boolean {
        connection.connect()
        val result = org.signal.network.api.RateLimitChallengeApi(connection.authenticated)
            .submitCaptchaChallenge(challenge, captcha)
        if (result !is org.signal.network.NetworkResult.Success) {
            Timber.w("signal proof: the server did not take the captcha (%s)", result::class.java.simpleName)
        }
        return result is org.signal.network.NetworkResult.Success
    }

    private fun runPreKeys(maintenanceOnly: Boolean): String =
        SendTimings.during(SendTimings.Activity.PREKEYS) { runPreKeysNow(maintenanceOnly) }

    private fun runPreKeysNow(maintenanceOnly: Boolean): String {
        connection.connect()
        return try {
            val uploader = PreKeyUploader(
                account,
                connection,
                { SignalPreKeyStore(database, it) },
                { SignalSignedPreKeyStore(database, it) },
                { SignalKyberPreKeyStore(database, it) }
            )
            // ⚠ Only for the deliberate, whole-batch upload. This used to run on every
            // maintenance pass as well -- and `SignalSyncWorker` calls that every fifteen
            // minutes -- so the phone asked the server for its prekey counts, for the ACI and
            // again for the PNI, before and after doing nothing at all. Roughly four hundred
            // requests a day on a device built to stay asleep, none of which changed a
            // decision: maintenance now reads counts only once it has decided to act.
            val before = if (maintenanceOnly) null else uploader.serverCounts()
            val result = if (maintenanceOnly) uploader.maintain() else uploader.uploadAll()
            // ⚠ A refusal is thrown, not returned as prose. Both callers wrapped this in
            // runCatching and logged whatever came back at INFO, so an upload the server
            // refused -- most likely right after linking, on the flaky connection a QR scan
            // tends to happen over -- was recorded as a success and never tried again. The
            // device then lived its whole life advertising one signed prekey and one
            // last-resort key, which is the degraded path this class exists to avoid.
            val outcome = when (result) {
                is PreKeyUploader.Result.Uploaded -> "uploaded"
                is PreKeyUploader.Result.NotNeeded -> "nothing owed"
                is PreKeyUploader.Result.Failed -> throw IllegalStateException(result.reason)
            }
            // Asked of the server after anything was actually sent. The upload's own 200 says
            // the request was accepted; this says the keys are there to be handed out. Nothing
            // is asked when nothing was owed, which is the overwhelmingly common case.
            when {
                before != null ->
                    "$outcome | server before: $before | after: ${uploader.serverCounts()}"
                result is PreKeyUploader.Result.Uploaded ->
                    "$outcome | server after: ${uploader.serverCounts()}"
                else -> outcome
            }
        } finally {
            // The socket is shared and long-lived, so it is not disconnected here; closing is
            // [disconnect]. Nor is the reader lock touched: this sends and requests, it never
            // calls readMessageBatch, so it was never a reader.
            //
            // It used to unlock anyway, which throws IllegalMonitorStateException from a
            // finally -- after the network work had already succeeded. The message went out
            // and then the exception ate the code that files it, so a sent message reached
            // everybody else and never appeared in the sender's own thread.
        }
    }

    /**
     * Connects, drains whatever the server is holding, and decrypts it.
     *
     * The receive half of what the bridge used to do, end to end.
     */
    fun receive(
        events: SignalEvents,
        onNamesLearned: () -> Unit = {}
    ): String {
        // If a listen loop already has the socket there is nothing to catch up on -- it is
        // reading continuously -- and joining in would only take messages away from it.
        if (!socketReader.tryLock()) return "already listening"
        connection.connect()
        // Marked so a slow send can say a drain was running beside it; left in the finally
        // below, so entered only once nothing before the try can throw past it.
        SendTimings.enter(SendTimings.Activity.DRAIN)
        return try {
            val result = SignalReceiver(
                database, account, SignalDataStore(database, account), connection,
                SignalNetworkConfig.currentCertificateValidator(), attachmentsFor(connection),
                contacts, blocks, keys, StoreEvents(events, onNamesLearned),
                placeholders(), build()
            ).drain()
            "envelopes=${result.envelopes} decrypted=${result.decrypted} failed=${result.failed} " +
                "stored=${result.stored} queue-emptied=${result.queueEmptied} senders=${result.senders.size}"
        } finally {
            // Paired with the tryLock above. This one IS a reader -- it calls drain(), which
            // calls readMessageBatch -- so it holds the lock for the duration and must give
            // it back. The socket itself stays open: it is shared, and closing is
            // [disconnect].
            SendTimings.leave(SendTimings.Activity.DRAIN)
            socketReader.unlock()
        }
    }

    /**
     * A new group's revision. `GroupsV2Operations.createNewGroup` builds one at zero, and the
     * update that announces it carries that number -- so a recipient's client knows it is
     * looking at the group's first state rather than something it has missed changes to.
     */
    private val NEW_GROUP_REVISION = 0

    /**
     * Makes a group and returns the thread it will appear under.
     *
     * See [SignalGroups.create]. Nothing is filed here: a conversation in this app exists
     * because a message is in it, so the group becomes visible when the first one is sent --
     * which is what the caller does next, and is also what tells the members it exists at all.
     */
    fun createGroup(title: String, memberAcis: List<String>): CreatedGroup {
        connection.connect()
        val masterKey = SignalGroups(connection, account, contacts).create(title, memberAcis)
        val bytes = masterKey.serialize()
        val groupId = ContentNormalizer.groupIdForCheck(bytes)
        if (groupId.isBlank()) {
            Timber.w("signal groups: made a group whose id would not derive")
            throw com.wanderwildwood.kotozute.repository.GroupNotMade(
                com.wanderwildwood.kotozute.repository.GroupNotMade.Why.UNADDRESSABLE
            )
        }
        // Told to its members, which is upstream's last step in `GroupManagerV2.createGroup`
        // and not an optional one: a group nobody has been told about is a group only this
        // phone and the server know exists.
        //
        // Best effort, and deliberately so. The group is already made -- refusing to hand it
        // back because the notice did not go out would leave a real group on the account with
        // no way to reach it from here. A member who missed this learns of the group from the
        // first message sent in it, which carries the same key and revision.
        val told = runCatching {
            // The group's members as the server accepted them, not the list that was asked
            // for. A member whose profile credential could not be fetched is turned into an
            // *invitation* rather than a member, and upstream does not send them this: its
            // destinations are the group's members, and an invited person learns of the group
            // from the invitation in its state. Sending to them anyway is a message their
            // client discards for coming from outside a group they are not yet in.
            val members = SignalGroups(connection, account, contacts).fetch(bytes)
                ?.members
                .orEmpty()
                .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
                .filter { it.toString() != account.credentials().aci }
            SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendGroupUpdate(
                bytes, members, NEW_GROUP_REVISION,
                // The group was just read, and kept with its endorsements, by the fetch above.
                sendState = runCatching { GroupSendStateStore(database).load(bytes) }.getOrNull()
                    ?.let { sendRoute(it, SenderKeySwitch.legacyOnly(context)) }
            )
        }.onFailure { Timber.w(it, "signal groups: could not tell the members") }.getOrNull()
        // ⚠ Not swallowed, only deferred by two lines: a null here fails the check below and
        // is reported as the group existing while nobody has been told about it. The group is
        // still returned on purpose -- it exists on the server either way, and pretending it
        // does not would leave somebody unable to open a group they have just made.
        if (told !is SignalSender.Result.Sent) {
            Timber.w("signal groups: the group was made but its members were not told")
        }

        return CreatedGroup(
            masterKey = bytes,
            threadKey = "group:$groupId",
            told = told is SignalSender.Result.Sent
        )
    }

    /**
     * A group that now exists, and where it will show up.
     *
     * [told] is whether its members have been told. False means the group is real and nobody
     * else knows yet; the first message sent in it carries the same group context and puts
     * that right.
     */
    data class CreatedGroup(
        val masterKey: ByteArray,
        val threadKey: String,
        val told: Boolean = false
    )

    /**
     * The group a send goes to, as kept locally, read from the server only when it has to be.
     *
     * Upstream reads its own group table for every group send and asks the server only for
     * what that table says is missing (`GroupSendUtil.sendMessage`). This app asked the server
     * for the whole group before every message, reaction, deletion and edit -- a request per
     * send on top of the send, and part of what made larger groups run into Signal's rate
     * limit. It reads again when [GroupSendState.refreshReason] says so: a newer revision seen,
     * a change made here, the endorsements missing or within two hours of expiring, or the
     * server last having said this account is not a member.
     *
     * When that read cannot be made (no network, the server having a moment) and a kept copy
     * exists, the kept copy is used, as upstream sends with "what we have". Only with nothing
     * kept is it the old refusal. Being removed and the group having ended are still refused.
     */
    private fun groupForSend(masterKey: ByteArray): GroupSendState.Plan {
        // Read once, so one send is wholly one way or the other.
        val legacyOnly = SenderKeySwitch.legacyOnly(context)
        val store = GroupSendStateStore(database)
        val group = GroupSendState.forSend(
            masterKey = masterKey,
            stored = runCatching { store.load(masterKey) }
                .onFailure { Timber.w(it, "signal group send: could not read the kept group") }
                .getOrNull(),
            now = System.currentTimeMillis(),
            fetch = {
                SendTimings.current()?.count(SendTimings.Stage.GROUP_READ, SendTimings.Count.GROUP_FETCHED)
                SignalGroups(connection, account, contacts).fetchOutcome(masterKey)
            },
            reload = { runCatching { store.load(masterKey) }.getOrNull() },
            legacyOnly = legacyOnly
        )
        return GroupSendState.Plan(group, sendRoute(group, legacyOnly))
    }

    /**
     * The kept group to send by, or null to send the old way, one by one: when the switch
     * [SenderKeySwitch] is on.
     */
    private fun sendRoute(group: GroupSendState.Stored, legacyOnly: Boolean): GroupSendState.Stored? =
        if (legacyOnly) {
            Timber.i("signal group send: set to go one by one")
            null
        } else {
            group
        }

    /**
     * Sends to a group, by the membership kept for it. See [groupForSend].
     *
     * @throws SendRefused naming the reason if it could not be sent.
     */
    fun sendToGroup(
        masterKey: ByteArray,
        body: String,
        expiresInSeconds: Int = 0,
        expireTimerVersion: Int = 0,
        quote: SignalQuote? = null,
        timestamp: Long = System.currentTimeMillis(),
        /**
         * Names for turning "@Name" into mentions, on top of every member's own. Those who
         * have written in the group, as the thread shows them, so what the picker offered
         * still matches. See [OutgoingMentions].
         */
        mentionNames: Map<String, String> = emptyMap(),
        styles: List<BodyStyles.Range> = emptyList(),
        attachments: List<String> = emptyList(),
        viewOnce: Boolean = false
    ): Long {
        // Before the connection, not only inside the sender: a body over the limit is refused
        // whatever the network says, and checking it after connecting kept the person waiting
        // half a minute to be told so. [SignalSender.sendToGroup] keeps the same check as the backstop.
        if (SignalSender.isBodyTooLong(body)) throw SendRefused(SendFailure.TooLong)
        timedConnect()
        // ⚠ Which kind of "no" matters. Being removed from a group is permanent and there is
        // nothing to try again; a server that would not answer is a minute's wait. Both used
        // to arrive as "could not read the group's members", which tells somebody to keep
        // retrying something that will never work.
        val group = groupForSend(masterKey)
        SendTimings.current()?.lap(SendTimings.Stage.GROUP_READ)
        // An announcement group takes messages from its administrators only. Sending anyway
        // succeeds locally and is discarded by every recipient -- the message is lost behind a
        // tick, with nothing to tell the sender it did not arrive. Refused here instead, where
        // the refusal can be shown.
        if (group.announcementOnly && account.credentials().aci !in group.admins) {
            throw SendRefused(SendFailure.AdminsOnly)
        }
        val members = group.members
            .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
            // Not ourselves: our own devices get the message as a sync, and encrypting to
            // our own address as though we were a peer is not the same thing.
            .filter { it.toString() != account.credentials().aci }
        // Every member can be mentioned, including one who has never written here: the group
        // has just said who is in it.
        val encoded = OutgoingMentions.encode(body, memberNames(members.map { it.toString() }) + mentionNames, styles)
        SendTimings.current()?.let { t ->
            t.recipients(members.size)
            t.lap(SendTimings.Stage.MEMBER_NAMES)
        }
        return when (
            val r = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendToGroup(masterKey, members, encoded.body, expiresInSeconds, expireTimerVersion, group.revision, quote, timestamp, encoded.mentions, encoded.styles, attachments, viewOnce, group.route)
        ) {
            is SignalSender.Result.Sent -> r.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(r.failure)
        }
    }

    /**
     * Hangs an emoji on a message, or takes one back.
     *
     * [targetAuthor] is whoever wrote the message being reacted to -- this account when it is
     * one of ours, which is why it is asked for rather than assumed to be the other party.
     */
    fun sendReaction(
        recipient: String,
        emoji: String,
        remove: Boolean,
        targetAuthor: String,
        targetSentTimestamp: Long
    ): Long {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: throw IllegalStateException("not a service id: $recipient")
        val author = org.signal.core.models.ServiceId.parseOrNull(targetAuthor)
            ?: throw IllegalStateException("not a service id: $targetAuthor")
        connection.connect()
        return when (
            val result = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendReaction(serviceId, emoji, remove, author, targetSentTimestamp)
        ) {
            is SignalSender.Result.Sent -> result.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(result.failure)
        }
    }

    /**
     * Sends a wordless message -- a pin, a poll, a vote -- into [threadKey], a person's or a
     * group's. See [SignalSender.sendExtra]. Returns its timestamp; throws as a send does.
     */
    fun sendExtra(
        threadKey: String,
        masterKey: ByteArray?,
        what: String,
        expiresInSeconds: Int = 0,
        extra: org.whispersystems.signalservice.api.messages.SignalServiceDataMessage.Builder.() -> Unit
    ): Long {
        connection.connect()
        val result = if (masterKey != null) {
            val group = groupForSend(masterKey)
            val self = account.credentials().aci
            val members = group.members
                .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
                .filter { it.toString() != self }
            callSender().sendExtraToGroup(masterKey, members, group.revision, what, expiresInSeconds, group.route, extra)
        } else {
            val serviceId = org.signal.core.models.ServiceId.parseOrNull(threadKey.removePrefix("direct:"))
                ?: throw IllegalStateException("not a service id")
            callSender().sendExtra(serviceId, what, expiresInSeconds, extra)
        }
        return when (result) {
            is SignalSender.Result.Sent -> result.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(result.failure)
        }
    }

    /**
     * Takes one of this account's own messages back, for everyone it was sent to.
     *
     * [targetSentTimestamp] is the timestamp the message went out with, which is how Signal
     * names a message everywhere. The author is always this account -- a withdrawal of
     * somebody else's message is not a thing anyone but a group admin can do, and this app
     * has no admin path.
     */
    fun sendRemoteDelete(recipient: String, targetSentTimestamp: Long): Long {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: throw IllegalStateException("not a service id: $recipient")
        connection.connect()
        return when (
            val result = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendRemoteDelete(serviceId, targetSentTimestamp)
        ) {
            is SignalSender.Result.Sent -> result.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(result.failure)
        }
    }

    /** The same, into a group, which means every member it can reach. */
    fun sendRemoteDeleteToGroup(masterKey: ByteArray, targetSentTimestamp: Long): Long {
        connection.connect()
        // ⚠ Which kind of "no" matters. Being removed from a group is permanent and there is
        // nothing to try again; a server that would not answer is a minute's wait. Both used
        // to arrive as "could not read the group's members", which tells somebody to keep
        // retrying something that will never work.
        val group = groupForSend(masterKey)
        val members = group.members
            .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
            .filter { it.toString() != account.credentials().aci }
        return when (
            val result = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendRemoteDeleteToGroup(masterKey, members, targetSentTimestamp, group.revision, group.route)
        ) {
            is SignalSender.Result.Sent -> result.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(result.failure)
        }
    }

    /** The same, into a group, which means every member it can reach. */
    fun sendReactionToGroup(
        masterKey: ByteArray,
        emoji: String,
        remove: Boolean,
        targetAuthor: String,
        targetSentTimestamp: Long
    ): Long {
        val author = org.signal.core.models.ServiceId.parseOrNull(targetAuthor)
            ?: throw IllegalStateException("not a service id: $targetAuthor")
        connection.connect()
        // ⚠ Which kind of "no" matters. Being removed from a group is permanent and there is
        // nothing to try again; a server that would not answer is a minute's wait. Both used
        // to arrive as "could not read the group's members", which tells somebody to keep
        // retrying something that will never work.
        val group = groupForSend(masterKey)
        val members = group.members
            .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
            .filter { it.toString() != account.credentials().aci }
        return when (
            val result = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendReactionToGroup(masterKey, members, emoji, remove, author, targetSentTimestamp, group.revision, group.route)
        ) {
            is SignalSender.Result.Sent -> result.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(result.failure)
        }
    }

    /**
     * Blocks or unblocks one person, by sending the account's list back with them added or
     * taken out.
     *
     * ⚠ Refuses unless the primary has already sent this device the list. Signal's blocked
     * sync replaces rather than adds, so blocking somebody while holding no list would
     * silently unblock everyone else on it -- a failure whose only symptom is a person
     * getting through months later. [requestBlockedList] asks; this waits to be told.
     */
    fun setBlocked(aci: String, blocked: Boolean): Boolean {
        if (!blocks.known()) return false
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(aci) ?: return false

        val updated = SignalBlockList.edit(
            blocks.individuals(), serviceId.toString(), blocked, System.currentTimeMillis()
        )

        connection.connect()
        val individuals = updated.mapNotNull { one ->
            val id = one.aci?.let { org.signal.core.models.ServiceId.parseOrNull(it) }
                as? org.signal.core.models.ServiceId.ACI
            if (id == null && one.e164 == null) null
            else BlockedListMessage.Individual(id, one.e164.orEmpty(), one.blockedAt)
        }
        val groupIds = blocks.groups().map { BlockedListMessage.Group(it, 0L) }

        return when (
            SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendBlockedList(individuals, groupIds)
        ) {
            is SignalSender.Result.Sent -> {
                // Only after the account has taken it. The list held here is a copy of the
                // account's, and a copy that ran ahead of it would be a lie the next sync
                // would silently correct.
                blocks.store(updated, blocks.groups())
                // A genuinely local decision, and the only one this app makes that a storage
                // record carries. Marked so a future sync knows this row differs from the
                // account's copy -- nothing pushes it yet, and the legacy blocked-list sync
                // above is what actually tells the account today.
                runCatching { contacts.rotateStorageId(serviceId.toString()) }
                    .onFailure { Timber.w(it, "signal blocked: could not mark the row for a push") }
                true
            }
            is SignalSender.Result.Failed -> false
        }
    }

    /**
     * Tells one person that messages up to [upToTs] have been read.
     *
     * The timestamps Signal names a message by are the ones it was sent with, so the rows
     * being marked supply them; a receipt for a timestamp nobody sent means nothing.
     */
    /**
     * A voice note from [author] sent at [sentAt] was listened to here: our other devices are
     * told, and [author] is too when [receipt] -- the account's read-receipt setting.
     */
    fun sendListened(author: String, sentAt: Long, receipt: Boolean) {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(author) ?: return
        connection.connect()
        val sender = callSender()
        sender.sendViewedSync(serviceId, sentAt)
        // Owed, not dropped, like the read and delivery receipts: upstream's
        // `SendViewedReceiptJob` is the same day of unlimited attempts, and since f7174c6658 a
        // challenge or a rate limit is retried with backoff rather than failing it.
        if (receipt && !sentOrNoted(sender.sendViewedReceipt(serviceId, listOf(sentAt)))) {
            Timber.w("signal receipt: could not send a viewed receipt; will keep trying")
            owe(author, listOf(sentAt), SignalReceiptStore.Kind.VIEWED_RECEIPT)
        }
    }

    /** A viewed receipt owed from an earlier attempt. See [SignalSender.sendViewedReceipt]. */
    private fun sendViewedReceipt(recipient: String, timestamps: List<Long>): Boolean {
        if (timestamps.isEmpty()) return true
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient) ?: return false
        return sentOrNoted(callSender().sendViewedReceipt(serviceId, timestamps))
    }

    /**
     * Whether a receipt went; and, when the server refused it with a challenge or a rate limit,
     * the wait before owed receipts are tried again ([ReceiptBackoff]).
     */
    private fun sentOrNoted(result: SignalSender.Result): Boolean {
        if (result is SignalSender.Result.Failed) ReceiptBackoff.refused(result.failure)
        return result is SignalSender.Result.Sent
    }

    fun sendReadReceipt(recipient: String, timestamps: List<Long>): Boolean {
        if (timestamps.isEmpty()) return true
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient) ?: return false
        connection.connect()
        return sentOrNoted(
            SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendReadReceipt(serviceId, timestamps)
        )
    }

    /**
     * Forgets a message this device sent, so a retry receipt can never resend it.
     *
     * For a withdrawal: the whole promise of taking a message back is that it does not come
     * back. See [SignalMessageLog.forgetSent].
     */
    fun forgetSentMessage(sentTimestamp: Long): Int = SignalMessageLog(database).forgetSent(sentTimestamp)

    /**
     * Empties the resend log. See [SignalMessageLog.forgetEverything] -- for the case where
     * every message goes at once and there are no timestamps left to name.
     */
    fun forgetEverySentMessage(): Int = SignalMessageLog(database).forgetEverything()

    /**
     * Tells this account's own devices what was read here. Not a receipt; see the sender.
     *
     * @param read whoever wrote each message, and the timestamp they sent it with.
     */
    /** What this device calls each member, for those it has a name for. */
    private fun memberNames(acis: List<String>): Map<String, String> =
        acis.mapNotNull { aci -> runCatching { contacts.nameFor(aci) }.getOrNull()?.takeIf { it.isNotBlank() }?.let { aci to it } }
            .toMap()

    /** A group's members and their names, from the server's own list. Blocking; throws offline. */
    fun groupMemberNames(masterKey: ByteArray): Map<String, String> {
        connection.connect()
        val group = (SignalGroups(connection, account, contacts).fetchOutcome(masterKey) as? SignalGroups.Outcome.Got)?.group
            ?: return emptyMap()
        return memberNames(group.members.filter { it != account.credentials().aci })
    }

    /** Sends an edit of one of this account's messages to one person. See [SignalSender.sendEdit]. */
    fun sendEdit(recipient: String, targetSentAt: Long, body: String, expiresInSeconds: Int, timerVersion: Int, timestamp: Long, quote: SignalQuote? = null): Long {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: throw IllegalStateException("not a service id: $recipient")
        connection.connect()
        return when (val r = SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).sendEdit(serviceId, targetSentAt, body, expiresInSeconds, timerVersion, timestamp, quote)) {
            is SignalSender.Result.Sent -> r.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(r.failure)
        }
    }

    /** The same, to a group, refused where the group itself refuses a message. */
    fun sendEditToGroup(masterKey: ByteArray, targetSentAt: Long, body: String, expiresInSeconds: Int, timerVersion: Int, timestamp: Long, quote: SignalQuote? = null): Long {
        connection.connect()
        val group = groupForSend(masterKey)
        if (group.announcementOnly && account.credentials().aci !in group.admins) {
            throw SendRefused(SendFailure.AdminsOnly)
        }
        val members = group.members
            .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
            .filter { it.toString() != account.credentials().aci }
        return when (val r = SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).sendEditToGroup(masterKey, members, group.revision, targetSentAt, body, expiresInSeconds, timerVersion, timestamp, group.route, quote)) {
            is SignalSender.Result.Sent -> r.timestamp
            is SignalSender.Result.Failed -> throw SendRefused(r.failure)
        }
    }

    /**
     * Tells this account's other devices that messages in one conversation were deleted here.
     * [peer] names a one-to-one conversation, [groupId] a group's; exactly one of them.
     */
    /** See [SignalSender.sendConversationDelete]. */
    fun sendConversationDelete(peer: String?, groupId: ByteArray?, recent: List<Pair<String, Long>>): Boolean {
        val conversation = when {
            groupId != null -> org.whispersystems.signalservice.internal.push.ConversationIdentifier(
                threadGroupId = okio.ByteString.of(*groupId)
            )
            peer != null -> org.signal.core.models.ServiceId.parseOrNull(peer)?.let {
                org.whispersystems.signalservice.internal.push.ConversationIdentifier(threadServiceIdBinary = it.toByteString())
            }
            else -> null
        } ?: return false
        val named = recent.mapNotNull { (author, at) ->
            org.signal.core.models.ServiceId.ACI.parseOrNull(author)?.let { it to at }
        }
        if (named.isEmpty()) return true
        connection.connect()
        return callSender().sendConversationDelete(conversation, named) is SignalSender.Result.Sent
    }

    fun sendDeleteForMe(peer: String?, groupId: ByteArray?, messages: List<Pair<String, Long>>): Boolean {
        val conversation = when {
            groupId != null -> org.whispersystems.signalservice.internal.push.ConversationIdentifier(
                threadGroupId = okio.ByteString.of(*groupId)
            )
            peer != null -> org.signal.core.models.ServiceId.parseOrNull(peer)?.let {
                org.whispersystems.signalservice.internal.push.ConversationIdentifier(threadServiceIdBinary = it.toByteString())
            }
            else -> null
        } ?: return false
        val named = messages.mapNotNull { (author, at) ->
            org.signal.core.models.ServiceId.ACI.parseOrNull(author)?.let { it to at }
        }
        if (named.isEmpty()) return true
        connection.connect()
        return SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).sendDeleteForMe(conversation, named) is SignalSender.Result.Sent
    }

    /** See [SignalSender.sendViewOnceOpenSync]. */
    fun sendViewOnceOpened(author: String, sentAt: Long): Boolean {
        val id = org.signal.core.models.ServiceId.parseOrNull(author) ?: return false
        connection.connect()
        return callSender().sendViewOnceOpenSync(id, sentAt) is SignalSender.Result.Sent
    }

    fun sendReadSync(read: List<Pair<String, Long>>): Boolean {
        val named = read.mapNotNull { (author, at) ->
            org.signal.core.models.ServiceId.ACI.parseOrNull(author)?.let { it to at }
        }
        if (named.isEmpty()) return true
        connection.connect()
        return SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).sendReadSync(named) is SignalSender.Result.Sent
    }

    private fun callSender() = SignalSender(
        SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
        SignalDataStore(database, account), connection, contacts
    )

    /** One call message to one person. See [SignalSender.sendCallMessage]. */
    internal fun sendCallMessage(
        recipient: String,
        message: org.whispersystems.signalservice.api.messages.calls.SignalServiceCallMessage
    ): SignalSender.CallSend {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: return SignalSender.CallSend.NO_SUCH_USER
        connection.connect()
        return callSender().sendCallMessage(serviceId, message)
    }

    /** How a call went here, for our other devices. See [SignalSender.sendCallEvent]. */
    internal fun sendCallEvent(peer: String, callId: Long, outgoing: Boolean, video: Boolean, accepted: Boolean) {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(peer) ?: return
        connection.connect()
        callSender().sendCallEvent(serviceId, callId, outgoing, video, accepted)
    }

    /** A call deleted here, for our other devices. See [SignalSender.sendCallDeleted]. */
    internal fun sendCallDeleted(peer: String, callId: Long, at: Long, outgoing: Boolean, video: Boolean): Boolean {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(peer) ?: return false
        connection.connect()
        return callSender().sendCallDeleted(serviceId, callId, at, outgoing, video) is SignalSender.Result.Sent
    }

    /**
     * Missed calls with [peer] seen here, for our other devices; owed and retried if it does not
     * go, as upstream's `CallLogEventSendJob` is a day of unlimited attempts.
     */
    internal fun sendCallsRead(peer: String, callId: Long?, at: Long) {
        val conversationId = SignalCalls.conversationIdOf(peer) ?: return
        val went = runCatching {
            connection.connect()
            callSender().sendCallsRead(conversationId, callId, at) is SignalSender.Result.Sent
        }.onFailure { Timber.w(it, "signal calls: telling our own devices a call was seen threw") }
            .getOrDefault(false)
        if (!went) {
            Timber.w("signal calls: could not say a missed call was seen; will keep trying")
            runCatching { SignalReceiptStore(database).owe(peer, listOf(at), SignalReceiptStore.Kind.CALLS_READ) }
                .onFailure { Timber.w(it, "signal calls: could not note that one is owed; it is lost") }
        }
    }

    /** A group's members for typing messages, by master key, and when they were read. */
    private val typingMembers = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<org.signal.core.models.ServiceId>>>()

    /**
     * Tells [recipient], or the group with [masterKey], that we started or stopped typing.
     * See [SignalSender.sendTyping].
     *
     * A group's members are read once and kept for a few minutes: a typing message goes every
     * ten seconds while somebody writes, and asking the server who is in the group each time
     * would cost more than the message.
     */
    internal fun sendTyping(recipient: String?, masterKey: ByteArray?, started: Boolean) {
        connection.connect()
        if (masterKey == null) {
            val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient ?: return) ?: return
            callSender().sendTyping(listOf(serviceId), started, null)
            return
        }
        val key = android.util.Base64.encodeToString(masterKey, android.util.Base64.NO_WRAP)
        val now = System.currentTimeMillis()
        val members = typingMembers[key]?.takeIf { now - it.first < TYPING_MEMBERS_FOR_MS }?.second ?: run {
            // The kept group, not a fetch: see [groupForSend].
            val group = runCatching { groupForSend(masterKey) }.getOrNull() ?: return
            val self = account.credentials().aci
            group.members
                .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
                .filter { it.toString() != self }
                .also { typingMembers[key] = now to it }
        }
        val groupId = runCatching {
            org.signal.libsignal.zkgroup.groups.GroupSecretParams
                .deriveFromMasterKey(org.signal.libsignal.zkgroup.groups.GroupMasterKey(masterKey))
                .publicParams.groupIdentifier.serialize()
        }.getOrNull() ?: return
        callSender().sendTyping(members, started, groupId)
    }

    /**
     * Sets a group's disappearing-messages timer: upstream's `GroupManagerV2.updateGroupTimer`.
     *
     * A group's timer is part of the group's state on the server, not something a message
     * asserts, so this is a change to the group -- signed by the server, then told to the
     * members with the signature so they can apply it without asking.
     */
    internal fun setGroupTimer(masterKey: ByteArray, seconds: Int): SignalGroups.Changed {
        connection.connect()
        val groups = SignalGroups(connection, account, contacts)
        val outcome = groups.change(masterKey) { group, ops ->
            if (group.expiresInSeconds == seconds.toLong()) null
            else ops.createModifyGroupTimerChange(seconds)
        }
        if (outcome is SignalGroups.Changed.Done) {
            val self = account.credentials().aci
            val members = outcome.members
                .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
                .filter { it.toString() != self }
            // Told, but not a condition of the change: it is made once the server has it,
            // and a member who missed the message learns it from the group's next revision.
            callSender().sendGroupUpdate(masterKey, members, outcome.revision, seconds, outcome.signedChange)
        }
        return outcome
    }

    /** The relay servers for a call. See [SignalSender.turnServers]. */
    internal fun turnServers(): List<org.whispersystems.signalservice.api.messages.calls.TurnServerInfo>? {
        connection.connect()
        return callSender().turnServers()
    }

    /**
     * Somebody's identity key as this phone has it on record, serialized with its type byte.
     * Null when there is none -- and a call from somebody whose key is not on record is not
     * answered, which is upstream's rule too.
     */
    /**
     * Marks somebody's safety number verified, or clears it, and tells our other devices:
     * upstream's `IdentityUtil.markIdentityVerified` and `MultiDeviceVerifiedUpdateJob`.
     * The key recorded is the one held now, which is the one the person compared.
     */
    fun setVerified(aci: String, verified: Boolean): Boolean {
        val key = runCatching {
            protocol.aci().getIdentity(org.signal.libsignal.protocol.SignalProtocolAddress(aci, 1))
        }.getOrNull() ?: return false
        if (!(protocol as SignalDataStore).aciStore().setVerified(aci, key, verified)) return false
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(aci) ?: return true
        runCatching {
            connection.connect()
            callSender().sendVerifiedSync(
                org.whispersystems.signalservice.api.messages.multidevice.VerifiedMessage(
                    org.whispersystems.signalservice.api.push.SignalServiceAddress(serviceId), key,
                    if (verified) org.whispersystems.signalservice.api.messages.multidevice.VerifiedMessage.VerifiedState.VERIFIED
                    else org.whispersystems.signalservice.api.messages.multidevice.VerifiedMessage.VerifiedState.DEFAULT,
                    System.currentTimeMillis()
                )
            )
        }.onFailure { Timber.w(it, "signal identity: could not tell our other devices") }
        return true
    }

    internal fun identityKeyOf(aci: String): ByteArray? = runCatching {
        protocol.aci().getIdentity(org.signal.libsignal.protocol.SignalProtocolAddress(aci, 1))?.serialize()
    }.getOrNull()

    /**
     * Forgets the receiver's note of a ringing call, because the call machinery has settled
     * it. Without this the note would expire into a second, wrong "missed" line.
     */
    internal fun forgetRingingCall(callId: Long) {
        runCatching { SignalCallStore(database).take(callId) }
    }

    /** This account's own ACI identity key, serialized with its type byte. */
    internal fun ownIdentityKey(): ByteArray? = runCatching {
        protocol.aci().identityKeyPair.publicKey.serialize()
    }.getOrNull()

    /**
     * Tells one person that what they sent arrived on this phone.
     *
     * Called from the receive path for every message filed, not from the UI: nothing about it
     * is the reader's decision. See [SignalSender.sendDeliveryReceipt].
     */
    fun sendDeliveryReceipt(recipient: String, timestamps: List<Long>): Boolean {
        if (timestamps.isEmpty()) return true
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient) ?: return false
        return sentOrNoted(
            SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).sendDeliveryReceipt(serviceId, timestamps)
        )
    }

    /**
     * Asks a sender to send a message again, after this phone could not read it.
     *
     * See [SignalSender.sendRetryReceipt]. Best effort: the message is already unread, and
     * failing to ask leaves it exactly as it was.
     */
    fun sendRetryReceipt(
        recipient: String,
        error: org.signal.libsignal.protocol.message.DecryptionErrorMessage,
        groupId: ByteArray?
    ): Boolean {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient) ?: return false
        return SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).sendRetryReceipt(serviceId, error, groupId) is SignalSender.Result.Sent
    }

    /**
     * Sends something again for a recipient who could not read it. See [SignalSender.resend].
     */
    fun resend(recipient: String, sentTimestamp: Long, withSenderKey: Boolean = false): SignalEvents.Resend {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: return SignalEvents.Resend.GIVE_UP
        val result = SignalSender(
            SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
            SignalDataStore(database, account), connection, contacts
        ).resend(serviceId, sentTimestamp, withSenderKey)
        return when {
            result is SignalSender.Result.Sent -> SignalEvents.Resend.SENT
            result is SignalSender.Result.Failed && result.network -> SignalEvents.Resend.TRY_AGAIN
            else -> SignalEvents.Resend.GIVE_UP
        }
    }

    /**
     * Sends again to anybody still owed a message they asked for and did not get.
     *
     * The standing half of a retry receipt. Upstream needs nothing like this because every
     * send is a job and a failed job is retried for a day (`ResendMessageJob`); there is no
     * job queue here, so the attempt that failed has to be picked up by something that runs
     * again on its own.
     *
     * ⚠ **Not hung off the receive batch alone.** The obvious place was the end of a drain,
     * and the obvious place is wrong on the account this is for: the listen loop's read times
     * out after a minute and unwinds before the end-of-batch work, so on a phone nobody is
     * messaging the retry would wait for traffic that is not coming. It is called from key
     * maintenance instead, which the periodic worker runs every fifteen minutes whether or not
     * anything has arrived -- and from the end of a batch as well, because a batch arriving is
     * proof the socket is back.
     *
     * Giving up is its own step and says so: a request nobody could be reached about in a day
     * is one to stop waking the radio for, which is that job's own lifespan.
     *
     * ⚠ **Only a network failure stays owed.** A refusal is settled the first time it comes
     * back -- `ResendMessageJob.onShouldRetry` is `e instanceof PushNetworkException` and
     * nothing else -- so a rate limit is not answered with ninety-six more attempts.
     *
     * @return how many went.
     */
    fun retryOwedResends(): Int = SendTimings.during(SendTimings.Activity.RESENDS) { retryOwedResendsNow() }

    private fun retryOwedResendsNow(): Int {
        val log = SignalMessageLog(database)
        val owed = runCatching { log.owedResends() }
            .onFailure { Timber.w(it, "signal retry: could not read who is owed a resend") }
            .getOrDefault(emptyList())
        var sent = 0
        if (owed.isNotEmpty()) {
            connection.connect()
            owed.forEach { entry ->
                // A throw here is this app's own fault, not the server's answer, so it is kept
                // owed rather than given up on.
                val outcome = runCatching { resend(entry.recipient, entry.sentTimestamp) }
                    .onFailure { Timber.w(it, "signal retry: still could not send it again") }
                    .getOrDefault(SignalEvents.Resend.TRY_AGAIN)
                if (outcome == SignalEvents.Resend.SENT) sent++
                if (outcome == SignalEvents.Resend.GIVE_UP) {
                    Timber.w("signal retry: the server refused a resend; not asking it again")
                }
                if (outcome != SignalEvents.Resend.TRY_AGAIN) {
                    runCatching { log.clearResendOwed(entry.recipient, entry.sentTimestamp) }
                        .onFailure { Timber.w(it, "signal retry: could not clear a resend that is settled") }
                }
            }
            Timber.i("signal retry: %d of %d owed resend(s) went this time", sent, owed.size)
        }
        runCatching { log.abandonExpiredResends() }
            .onFailure { Timber.w(it, "signal retry: could not give up on the old ones") }
        // The same two moments suit the copies of group sends this account's other devices
        // are still owed: a batch arriving says the socket is back, and the periodic round
        // reaches a phone nobody is writing to.
        retryOwedTranscripts()
        return sent
    }

    /**
     * Sends this account's other devices the group-send transcripts they are still owed, under
     * each message's original timestamp. See [OwedTranscripts]. Connects only when something
     * is due, and never throws: what does not go stays owed.
     *
     * @return how many went.
     */
    fun retryOwedTranscripts(): Int = runCatching {
        if (OwedTranscripts(database).due().isEmpty()) return@runCatching 0
        connection.connect()
        SendTimings.during(SendTimings.Activity.OWED_TRANSCRIPTS) { callSender().sendOwedTranscripts() }
    }.onFailure { Timber.w(it, "signal transcript: could not try the owed copies; they stay owed") }
        .getOrDefault(0)

    /**
     * Tells every sender still owed a receipt that their message arrived.
     *
     * The mirror of [retryOwedResends] on the receiving side, and hung off the same two
     * moments for the same reasons: the end of a batch, because a batch arriving is proof the
     * socket is back, and the periodic round, because a phone nobody is messaging never has a
     * batch.
     *
     * ⚠ **Nothing in here clears what did not go.** Every swallowed failure below therefore
     * means the same thing -- the row stays owed and the next pass tries it again -- because a
     * receipt is cleared only inside a branch that has just seen it sent. That invariant is
     * what makes nine quiet `onFailure`s correct rather than nine holes, and it is stated once
     * here rather than nine times below.
     *
     * A `clear` that fails is the one exception, and costs a duplicate receipt that the far end
     * discards.
     *
     * @return how many people were told.
     */
    fun retryOwedReceipts(): Int {
        val store = SignalReceiptStore(database)
        var told = 0

        // ⚠ Nobody the service has already said is gone. Upstream draws this line inside each
        // job -- `onShouldRetry` is true for a `PushNetworkException` and **false** for a
        // `ServerRejectedException` -- so a refusal ends the work and a dropped connection does
        // not. Somebody who has left Signal is a refusal that will be repeated every time, and
        // a day of unlimited attempts at them is ninety-six wakeups for an answer already
        // known. Dropped rather than left to expire, so it stops now.
        val gone = runCatching { store.forget { contacts.isUnregistered(it) } }
            .onFailure { Timber.w(it, "signal receipt: could not drop what is owed to people who have left") }
            .getOrDefault(0)
        if (gone > 0) {
            Timber.i("signal receipt: dropped %d owed to somebody no longer on Signal", gone)
        }

        // ⚠ Not while the server has asked us to wait. A receipt it refused with a challenge or
        // a rate limit is kept, and tried again once the wait is over: upstream f7174c6658,
        // `tryPushChallengeAndToJobResult` / `RateLimited.toJobResult` with `defaultBackoff()`.
        // Only the receipts addressed to other people wait; nothing is dropped by waiting, and
        // the day's lifespan below still applies. See [ReceiptBackoff].
        val waitingUntil = ReceiptBackoff.waitingUntil()
        if (waitingUntil != null) {
            Timber.i(
                "signal receipt: the server refused one with a challenge or a rate limit; owed receipts wait %d s more",
                java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(waitingUntil - System.currentTimeMillis())
            )
        }

        // Delivery: one message per person, carrying their own timestamps.
        val deliveries = if (waitingUntil != null) emptyMap() else runCatching { store.owed(SignalReceiptStore.Kind.DELIVERY) }
            .onFailure { Timber.w(it, "signal receipt: could not read who is owed one") }
            .getOrDefault(emptyMap())
        if (deliveries.isNotEmpty()) {
            connection.connect()
            deliveries.forEach { (recipient, timestamps) ->
                // A refusal part-way through starts the wait for the rest too.
                if (ReceiptBackoff.waitingUntil() != null) return@forEach
                val went = runCatching { sendDeliveryReceipt(recipient, timestamps) }
                    .onFailure { Timber.w(it, "signal receipt: still could not tell them") }
                    .getOrDefault(false)
                if (went) {
                    told++
                    runCatching {
                        store.clear(recipient, timestamps, SignalReceiptStore.Kind.DELIVERY)
                    }.onFailure { Timber.w(it, "signal receipt: could not clear one that went") }
                }
            }
            Timber.i("signal receipt: told %d of %d sender(s) this time", told, deliveries.size)
        }

        // Read sync: **one** message to this account's own devices, carrying every pair at
        // once -- it is not addressed to the people the pairs name. So it goes or it does not,
        // and the whole lot is cleared together.
        val reads = runCatching { store.owed(SignalReceiptStore.Kind.READ_SYNC) }
            .onFailure { Timber.w(it, "signal read sync: could not read what is owed") }
            .getOrDefault(emptyMap())
        if (reads.isNotEmpty()) {
            val pairs = reads.flatMap { (author, timestamps) -> timestamps.map { author to it } }
            val went = runCatching { sendReadSync(pairs) }
                .onFailure { Timber.w(it, "signal read sync: still could not tell our own devices") }
                .getOrDefault(false)
            if (went) {
                told++
                reads.forEach { (author, timestamps) ->
                    runCatching {
                        store.clear(author, timestamps, SignalReceiptStore.Kind.READ_SYNC)
                    }.onFailure { Timber.w(it, "signal read sync: could not clear one that went") }
                }
                Timber.i("signal read sync: told our own devices about %d message(s)", pairs.size)
            }
        }

        // Read receipts: per person, like delivery, and the only one behind a setting. The
        // setting is read here rather than where the receipt was owed, so a backlog cannot go
        // out behind somebody who has turned receipts off since.
        if (readReceiptsEnabled() && waitingUntil == null) {
            val reads = runCatching { store.owed(SignalReceiptStore.Kind.READ_RECEIPT) }
                .onFailure { Timber.w(it, "signal receipt: could not read which read receipts are owed") }
                .getOrDefault(emptyMap())
            if (reads.isNotEmpty()) {
                connection.connect()
                reads.forEach { (recipient, timestamps) ->
                    if (ReceiptBackoff.waitingUntil() != null) return@forEach
                    val went = runCatching { sendReadReceipt(recipient, timestamps) }
                        .onFailure { Timber.w(it, "signal receipt: still could not send a read receipt") }
                        .getOrDefault(false)
                    if (went) {
                        told++
                        runCatching {
                            store.clear(recipient, timestamps, SignalReceiptStore.Kind.READ_RECEIPT)
                        }.onFailure { Timber.w(it, "signal receipt: could not clear a read receipt that went") }
                    }
                }
            }
            // Viewed receipts (a voice note listened to): behind the same setting, per person.
            val viewed = runCatching { store.owed(SignalReceiptStore.Kind.VIEWED_RECEIPT) }
                .onFailure { Timber.w(it, "signal receipt: could not read which viewed receipts are owed") }
                .getOrDefault(emptyMap())
            if (viewed.isNotEmpty()) {
                connection.connect()
                viewed.forEach { (recipient, timestamps) ->
                    if (ReceiptBackoff.waitingUntil() != null) return@forEach
                    val went = runCatching { sendViewedReceipt(recipient, timestamps) }
                        .onFailure { Timber.w(it, "signal receipt: still could not send a viewed receipt") }
                        .getOrDefault(false)
                    if (went) {
                        told++
                        runCatching {
                            store.clear(recipient, timestamps, SignalReceiptStore.Kind.VIEWED_RECEIPT)
                        }.onFailure { Timber.w(it, "signal receipt: could not clear a viewed receipt that went") }
                    }
                }
            }
        } else if (!readReceiptsEnabled()) {
            // Not held for later. Upstream's job returns without sending and is then finished
            // and gone; keeping them would be keeping a promise the account has withdrawn.
            // `SendViewedReceiptJob.onRun` reads the same setting for the viewed kind.
            listOf(SignalReceiptStore.Kind.READ_RECEIPT, SignalReceiptStore.Kind.VIEWED_RECEIPT).forEach { kind ->
                runCatching { store.drop(kind) }
                    .onSuccess { gone ->
                        if (gone > 0) {
                            Timber.i("signal receipt: dropped %d %s receipt(s); they are switched off", gone, kind.value)
                        }
                    }
                    .onFailure { Timber.w(it, "signal receipt: could not drop the %s receipts owed", kind.value) }
            }
        }

        // Missed calls seen here: one per conversation, at the newest time owed. The call id is
        // not kept, so it goes by the time alone, which the receiver accepts in its place.
        val callsRead = runCatching { store.owed(SignalReceiptStore.Kind.CALLS_READ) }
            .onFailure { Timber.w(it, "signal calls: could not read which call reads are owed") }
            .getOrDefault(emptyMap())
        callsRead.forEach { (peer, timestamps) ->
            val conversationId = SignalCalls.conversationIdOf(peer) ?: return@forEach
            val went = runCatching {
                connection.connect()
                callSender().sendCallsRead(conversationId, null, timestamps.max()) is SignalSender.Result.Sent
            }.onFailure { Timber.w(it, "signal calls: still could not say a call was seen") }
                .getOrDefault(false)
            if (went) {
                told++
                runCatching { store.clear(peer, timestamps, SignalReceiptStore.Kind.CALLS_READ) }
                    .onFailure { Timber.w(it, "signal calls: could not clear one that went") }
            }
        }

        runCatching { store.abandonExpired() }
            .onFailure { Timber.w(it, "signal receipt: could not give up on the old ones") }
        return told
    }

    /** Notes a receipt still owed; see [oweReadReceipt] for what a failure here costs. */
    private fun owe(recipient: String, timestamps: List<Long>, kind: SignalReceiptStore.Kind) {
        runCatching { SignalReceiptStore(database).owe(recipient, timestamps, kind) }
            .onFailure { Timber.w(it, "signal receipt: could not note that a %s receipt is owed; it is lost", kind.value) }
    }

    /** Notes that the person who wrote a message has not been told it was read here. */
    internal fun oweReadReceipt(recipient: String, timestamps: List<Long>) {
        runCatching {
            SignalReceiptStore(database)
                .owe(recipient, timestamps, SignalReceiptStore.Kind.READ_RECEIPT)
        }.onFailure {
            // ⚠ Lost if this throws. The read has already happened and nothing else records
            // the debt, so the sender is left with a message they can see was delivered and
            // never see was read. Said plainly rather than passed over: there is nowhere else
            // to put it, and failing the read itself to protect a receipt would be worse.
            Timber.w(it, "signal receipt: could not note that a read receipt is owed; it is lost")
        }
    }

    /** Notes that our own devices have not been told a conversation was read here. */
    internal fun oweReadSync(read: List<Pair<String, Long>>) {
        read.filterNot { it.first.isBlank() }
            .groupBy({ it.first }, { it.second })
            .forEach { (author, timestamps) ->
                runCatching {
                    SignalReceiptStore(database)
                        .owe(author, timestamps, SignalReceiptStore.Kind.READ_SYNC)
                }.onFailure {
                    // ⚠ Lost if this throws, like its sibling above. Nothing else records the
                    // debt, so this account's other devices never learn the message was read
                    // here and it stays bold on all of them. Nowhere else to put it, and
                    // failing the read to protect the note would be the worse trade.
                    Timber.w(it, "signal read sync: could not note that one is owed; it is lost")
                }
            }
    }

    /**
     * Says so if any number is held by more than one recipient row.
     *
     * The equivalent of upstream's `DuplicateE164MigrationJob`, minus the repair: see
     * [SignalContactStore.duplicateNumbers] for why looking is the whole of it here.
     *
     * @return how many numbers are duplicated; zero on a healthy store.
     */
    fun reportDuplicateNumbers(): Int {
        val dupes = runCatching { contacts.duplicateNumbers() }
            .onFailure {
                // ⚠ A failed health check reports **healthy**, which is the wrong direction for
                // a diagnostic and is still the better of the two: inventing a fault nobody can
                // find wastes the reader's time, and this number is only ever a report. It is
                // logged so an empty result and an unanswered one are not the same line.
                Timber.w(it, "signal contacts: could not check for duplicate numbers; reporting none")
            }
            .getOrDefault(emptyList())
        if (dupes.isNotEmpty()) {
            // Counts only. The numbers themselves are the thing this app exists to keep, and a
            // log is the one place they would leak out of it.
            Timber.w(
                "signal contacts: %d number(s) are held by more than one row (%s rows in total)",
                dupes.size,
                dupes.sumOf { it.second }
            )
        }
        return dupes.size
    }

    /**
     * Says so if any stored number is not shaped like a number.
     *
     * `BadE164MigrationJob`'s rule, without its repair. See
     * [SignalContactStore.malformedNumbers].
     */
    fun reportMalformedNumbers(): Int {
        val bad = runCatching { contacts.malformedNumbers() }
            .onFailure {
                // Same as the duplicate check above: a diagnostic that cannot run reports
                // nothing wrong, and says so here rather than looking like a clean store.
                Timber.w(it, "signal contacts: could not check the numbers' shape; reporting none")
            }
            .getOrDefault(0)
        if (bad > 0) {
            Timber.w("signal contacts: %d row(s) hold a number that is not shaped like one", bad)
        }
        return bad
    }

    /**
     * Runs a key transparency check if one is due. See [SignalKeyTransparency].
     *
     * Here rather than in the repository because this is where the account, the contacts and the
     * connection already are; the repository owns the two flags that outlive the process.
     */
    internal suspend fun checkKeyTransparency(
        now: Long,
        nextDueAt: Long,
        alreadyFailing: Boolean,
        setNextDueAt: (Long) -> Unit
    ): SignalKeyTransparency.Outcome =
        SignalKeyTransparency(account, contacts, connection)
            .checkIfDue(now, nextDueAt, alreadyFailing, setNextDueAt)

    /** Whether this device has been told the blocked list yet. */
    fun blockedListKnown(): Boolean = runCatching { blocks.known() }.getOrDefault(false)

    /**
     * Whether this person is blocked, by any of the names the account might have used.
     *
     * The number is looked up rather than required from the caller: a block can be held
     * against a phone number alone, and passing null here asked only half the question. Every
     * screen that greys out a blocked conversation went through this.
     *
     * ⚠ **Fails open, deliberately, and says so.** A read this cannot answer reports "not
     * blocked", so a message from somebody blocked would be filed and announced. Failing the
     * other way is worse rather than safer: every conversation would grey out and refuse to
     * send on one bad read, which is the app breaking rather than the app being careful. What
     * is not acceptable is doing it quietly.
     */
    /**
     * Whether the account's own records say it has accepted [serviceId] -- a contact record's
     * `whitelisted`, which is profile sharing -- or null when they say nothing about them.
     * Only a record that exists counts: the column's default is not an answer.
     */
    fun acceptedOnAccount(serviceId: String): Boolean? = runCatching {
        contacts.storageRecordFor(serviceId)?.let {
            org.whispersystems.signalservice.internal.storage.protos.StorageRecord.ADAPTER.decode(it).contact?.whitelisted
        }
    }.getOrNull()

    /** The same for a group, by its identifier in base64. */
    fun groupAcceptedOnAccount(groupId: String): Boolean? = runCatching {
        contacts.storageRecordForGroup(groupId)?.let {
            org.whispersystems.signalservice.internal.storage.protos.StorageRecord.ADAPTER.decode(it).groupV2?.whitelisted
        }
    }.getOrNull()

    /**
     * Tells our other devices how a message request was answered here: upstream's
     * `MultiDeviceMessageRequestResponseJob`. [aci] for a person, [groupId] for a group.
     */
    fun sendRequestResponse(aci: String?, groupId: ByteArray?, type: String): Boolean {
        val kind = org.whispersystems.signalservice.api.messages.multidevice.MessageRequestResponseMessage.Type.valueOf(type)
        val message = when {
            groupId != null -> org.whispersystems.signalservice.api.messages.multidevice.MessageRequestResponseMessage.forGroup(groupId, kind)
            else -> org.whispersystems.signalservice.api.messages.multidevice.MessageRequestResponseMessage.forIndividual(
                org.signal.core.models.ServiceId.parseOrNull(aci ?: return false) ?: return false, kind
            )
        }
        connection.connect()
        return callSender().sendMessageRequestResponse(message) is SignalSender.Result.Sent
    }

    /** A group as the server has it now, or null when it could not be read. */
    internal fun groupDetails(masterKey: ByteArray): SignalGroups.Group? {
        connection.connect()
        return SignalGroups(connection, account, contacts).fetch(masterKey)
    }

    /**
     * Makes [edit] to a group and tells everybody it concerns, with the server's signature:
     * the members as they were, and anybody the change adds, removes, lets in or turns away.
     * Returns the outcome; for a change made, what it did, for the conversation to say.
     */
    internal fun editGroup(masterKey: ByteArray, edit: GroupEdit): Pair<SignalGroups.Changed, List<GroupChangeLines.Line>> {
        connection.connect()
        val outcome = SignalGroups(connection, account, contacts).edit(masterKey, edit)
        if (outcome !is SignalGroups.Changed.Done) return outcome to emptyList()
        val self = account.credentials().aci.orEmpty()
        val concerned = when (edit) {
            is GroupEdit.Add -> edit.acis
            is GroupEdit.Remove -> listOf(edit.aci)
            is GroupEdit.Approve -> listOf(edit.aci)
            is GroupEdit.Deny -> listOf(edit.aci)
            else -> emptyList()
        }
        val recipients = (outcome.members + concerned).distinct()
            .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
            .filter { it.toString() != self }
        val change = runCatching {
            val params = org.signal.libsignal.zkgroup.groups.GroupSecretParams
                .deriveFromMasterKey(org.signal.libsignal.zkgroup.groups.GroupMasterKey(masterKey))
            connection.groupOperations.forGroup(params).decryptChange(
                org.signal.storageservice.storage.protos.groups.GroupChange.ADAPTER.decode(outcome.signedChange),
                org.whispersystems.signalservice.api.groupsv2.DecryptChangeVerificationMode.alreadyTrusted
            ).orElse(null)?.let { GroupChangeDeleteData.apply(it, edit.asksToDelete()) }
        }.onFailure { Timber.w(it, "signal groups: could not read our own change back") }.getOrNull()
        // Asked for only as far as the change the server signed really goes.
        val deleteData = GroupChangeDeleteData.toDeleteData(change)
        runCatching {
            callSender().sendGroupUpdate(
                masterKey, recipients, outcome.revision, 0, outcome.signedChange, deleteData = deleteData
            )
        }.onFailure { Timber.w(it, "signal groups: could not tell the members of a change") }
        // Only now: until the members have been told, our key for the group is still needed.
        if (edit is GroupEdit.End) SignalGroups(connection, account, contacts).noteEnded(masterKey, told = true)
        // The administrators' view: whoever made a change like these is one.
        return outcome to change?.let { GroupChangeLines.describe(it, self, selfAdmin = true) }.orEmpty()
    }

    /**
     * A group's invitation link: upstream's `GroupInviteLinkUrl`, the master key and the link's
     * password in a `GroupInviteLink`, URL-safe base64 after `https://signal.group/#`.
     */
    fun groupLink(masterKey: ByteArray, password: ByteArray): String {
        val link = org.signal.storageservice.storage.protos.groups.GroupInviteLink(
            contentsV1 = org.signal.storageservice.storage.protos.groups.GroupInviteLink.GroupInviteLinkContentsV1(
                groupMasterKey = okio.ByteString.of(*masterKey),
                inviteLinkPassword = okio.ByteString.of(*password)
            )
        )
        val encoded = android.util.Base64.encodeToString(
            link.encode(), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )
        return "https://signal.group/#$encoded"
    }

    /** Leaves a group, as a request's Delete does: upstream's `leaveGroupFromBlockOrMessageRequest`. */
    internal fun leaveGroup(masterKey: ByteArray): SignalGroups.Changed {
        connection.connect()
        val self = org.signal.core.models.ServiceId.ACI.parseOrNull(account.credentials().aci)
            ?: return SignalGroups.Changed.Failed("no account id")
        val outcome = SignalGroups(connection, account, contacts).change(masterKey) { group, ops ->
            if (self.toString() !in group.members) null
            else ops.createLeaveAndPromoteMembersToAdmin(self, emptyList())
        }
        if (outcome is SignalGroups.Changed.Done) {
            val members = outcome.members
                .mapNotNull { org.signal.core.models.ServiceId.parseOrNull(it) }
                .filter { it != self }
            callSender().sendGroupUpdate(masterKey, members, outcome.revision, 0, outcome.signedChange)
        }
        return outcome
    }

    fun isBlocked(aci: String): Boolean = runCatching {
        blocks.isBlocked(aci, contacts.numberFor(aci))
    }.onFailure {
        Timber.w(it, "signal blocked: could not read the list; treating this person as not blocked")
    }.getOrDefault(false)

    /**
     * Where muted and archived go once the account's records have been read.
     *
     * Settable rather than a constructor parameter for the same reason [onRejected] is: the
     * conversations live in Realm, a layer above this one, and this class is built first.
     */
    @Volatile
    internal var onConversationState: (List<SignalStorageService.ConversationState>) -> Unit = {}

    /**
     * Whether this account sends read receipts, asked fresh each time.
     *
     * A lambda rather than a value, and settable for the same reason [onRejected] is: the
     * preference lives a layer up and this class is built first. Asked *at the moment of
     * sending*, because a read receipt owed from yesterday must not go out behind somebody who
     * has turned receipts off since -- `SendReadReceiptJob.onRun` re-reads the setting and
     * returns without sending, rather than trusting the check made when the job was queued.
     *
     * Defaults to off. A receipt not sent is a smaller mistake than one sent against the
     * account's wishes, and this is only ever asked about work that is already owed.
     */
    @Volatile
    internal var readReceiptsEnabled: () -> Boolean = { false }

    /**
     * Where "the phone-number identity still has the primary's keys" is written down.
     *
     * Settable for the reason [onRejected] is: the preference lives a layer up. Upstream keeps
     * the same fact as `forcePniSignedPreKeyRotation`.
     */
    @Volatile
    internal var onPniRotationOwed: (Boolean) -> Unit = {}

    /**
     * Rotates the phone-number identity's keys when they are still the ones the primary made.
     *
     * The other half of [onPniRotationOwed], and the part upstream gives to `PreKeysSyncJob`:
     * it reads the flag as `pniRotationOverride` and clears it once it has rotated. Called from
     * the periodic round, which is the only thing here that comes back on its own.
     *
     * @return true if the rotation happened.
     */
    fun rotatePniIfOwed(): Boolean {
        connection.connect()
        val result = runCatching {
            PreKeyUploader(
                account,
                connection,
                { SignalPreKeyStore(database, it) },
                { SignalSignedPreKeyStore(database, it) },
                { SignalKyberPreKeyStore(database, it) }
            ).rotateNow(org.whispersystems.signalservice.api.push.ServiceIdType.PNI)
        }.onFailure { Timber.w(it, "signal keys: rotating the phone-number identity threw") }
            .getOrNull()
        return if (result is PreKeyUploader.Result.Uploaded) {
            Timber.i("signal keys: the phone-number identity is on its own keys again")
            true
        } else {
            Timber.w("signal keys: still on the primary's phone-number keys (%s)", result ?: "threw")
            false
        }
    }

    /**
     * One storage read at a time. Two at once would each compute a write against the same
     * manifest; the second would be refused as a conflict and read again, which is safe but
     * is two round trips to say one thing.
     */
    private val storageLock = Any()

    /** What this device wants a marked row to say, or null to leave the row alone. */
    internal var storageDesired: (SignalContactStore.Pending) -> SignalStorageWriter.Desired? = { null }

    /** The account's record as the last read took it, with its id. See [SignalStorageService]. */
    @Volatile private var accountRecord: Pair<ByteArray, ByteArray>? = null

    /** The pinned conversations the account's record names, as thread keys. Set by the repository. */
    internal var onPinnedRead: (List<String>) -> Unit = {}

    /** The pinned list this phone wants written, or null when it has nothing to change. */
    internal var pinsToWrite: () -> List<org.whispersystems.signalservice.internal.storage.protos.AccountRecord.PinnedConversation>? = { null }

    /** Told once the pinned list is on the account. */
    internal var onPinsWritten: () -> Unit = {}

    /** The account's "Keep muted chats archived", as each read finds it. Set by the repository. */
    internal var onKeepMutedArchivedRead: (Boolean) -> Unit = {}

    /** Upstream's `ChatsSettingsViewModel.setKeepMutedChatsArchived`: the setting, then a storage sync. */
    fun setKeepMutedChatsArchived(on: Boolean) = amendAccount { it.copy(keepMutedChatsArchived = on) }

    /**
     * A change to the account's own record still to be written -- a username, who sees the
     * number -- composed in order, and cleared once the account says it.
     */
    @Volatile private var accountEdit: ((org.whispersystems.signalservice.internal.storage.protos.AccountRecord) -> org.whispersystems.signalservice.internal.storage.protos.AccountRecord)? = null

    /** Queues [edit] on the account's record and writes it now, as upstream's `scheduleSyncForDataChange`. */
    private fun amendAccount(edit: (org.whispersystems.signalservice.internal.storage.protos.AccountRecord) -> org.whispersystems.signalservice.internal.storage.protos.AccountRecord) {
        synchronized(storageLock) {
            val before = accountEdit
            accountEdit = if (before == null) edit else { r -> edit(before(r)) }
        }
        runCatching { readStorage() }.onFailure { Timber.w(it, "signal storage: the account change waits for the next read") }
    }

    /**
     * The account's record, read fresh: the copy the last read took predates any write this
     * phone made since, and another device may have changed it too.
     */
    private fun ownAccountRecord(): org.whispersystems.signalservice.internal.storage.protos.AccountRecord? {
        runCatching { readStorage() }
        val raw = accountRecord?.first ?: return null
        return runCatching {
            org.whispersystems.signalservice.internal.storage.protos.StorageRecord.ADAPTER.decode(raw).account
        }.getOrNull()
    }

    /**
     * Reads the account's contact list out of the storage service, where modern Signal keeps
     * it, and writes this device's archive and mute changes back in the same pass, as Signal's
     * own `StorageSyncJob` does -- there is no setting for it in Signal and none here. Returns what the read did, as counts, for a status line to word
     * and a log to carry.
     *
     * A write refused because somebody else wrote first (409) is read again and tried once
     * more, as upstream's `StorageSyncJob` does. A second refusal waits for the next read.
     */
    fun readStorage(): ContactsReport = SendTimings.during(SendTimings.Activity.STORAGE) { readStorageNow() }

    private fun readStorageNow(): ContactsReport { synchronized(storageLock) {
        var retried = false
        while (true) {
            var outcome: SignalStorageWriter.Outcome? = null
            val report = readStorageOnce(
                { version, identifiers, ikm ->
                    outcome = pushStorage(version, identifiers, ikm, isRetry = retried)
                }
            )
            if (outcome is SignalStorageWriter.Outcome.Conflict && !retried) {
                retried = true
                Timber.i("signal storage write: another device wrote first; reading again")
                continue
            }
            return report
        }
    } }

    /**
     * Writes whatever is marked, against the manifest the read just held, and records what
     * went up.
     */
    private fun pushStorage(
        version: Long,
        identifiers: List<org.whispersystems.signalservice.internal.storage.protos.ManifestRecord.Identifier>,
        ikm: org.whispersystems.signalservice.api.storage.RecordIkm?,
        isRetry: Boolean
    ): SignalStorageWriter.Outcome {
        val guard = StorageWriteLoopGuard(StoredLoopGuardState(context))
        val now = System.currentTimeMillis()
        val edit = accountEdit
        val outcome = runCatching {
            SignalStorageWriter(connection, contacts, keys).write(
                manifestVersion = version,
                manifestIdentifiers = identifiers,
                recordIkm = ikm,
                desiredFor = storageDesired,
                send = true,
                account = accountRecord,
                pins = pinsToWrite(),
                accountEdit = edit,
                mayWrite = { records ->
                    when (val d = guard.onWriteAttempt(
                        StorageWriteLoopGuard.fingerprintOf(records), true, isRetry, now
                    )) {
                        StorageWriteLoopGuard.Decision.Allowed -> true
                        is StorageWriteLoopGuard.Decision.Denied -> {
                            // Upstream reports this at high priority; here it is the loudest
                            // line the log has. Something keeps undoing what this phone writes.
                            Timber.e("signal storage write: held back -- another device may be undoing it (%s, level %d)", d.cause, d.level)
                            false
                        }
                    }
                }
            )
        }.getOrElse {
            Timber.w(it, "signal storage write: threw")
            SignalStorageWriter.Outcome.Refused("${it.message}")
        }

        when (outcome) {
            is SignalStorageWriter.Outcome.Written -> {
                outcome.pushed.forEach { runCatching { contacts.markPushed(it.storageId, it.record) } }
                runCatching { onPinsWritten() }
                Timber.i(
                    "signal storage write: wrote %d record(s), replaced %d, now at version %d",
                    outcome.inserts, outcome.deletes, outcome.version
                )
                // As upstream does after every write, so the other devices read it now.
                connection.connect()
                SignalSender(
                    SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                    SignalDataStore(database, account), connection, contacts
                ).sendFetchLatestStorage()
            }
            is SignalStorageWriter.Outcome.AlreadyThere -> {
                runCatching { contacts.clearMarks(outcome.storageIds) }
                guard.onConverged()
                Timber.i("signal storage write: %d marked row(s) already match the account", outcome.storageIds.size)
            }
            SignalStorageWriter.Outcome.NothingToDo -> {
                guard.onConverged()
                // Nothing to change means the account already says what this phone does.
                runCatching { onPinsWritten() }
            }
            SignalStorageWriter.Outcome.Conflict -> guard.onWriteFailed(now)
            is SignalStorageWriter.Outcome.Refused -> {
                guard.onWriteFailed(now)
                Timber.w("signal storage write: not written -- %s", outcome.why)
            }
            is SignalStorageWriter.Outcome.WouldWrite -> Unit
        }
        // Written, or already what the account says: either way it is done. Only the edit this
        // write carried -- one queued meanwhile is a new object and waits for the next.
        val settled = outcome is SignalStorageWriter.Outcome.Written ||
            outcome is SignalStorageWriter.Outcome.AlreadyThere ||
            (outcome == SignalStorageWriter.Outcome.NothingToDo && accountRecord != null)
        if (settled && edit != null) synchronized(storageLock) { if (accountEdit === edit) accountEdit = null }
        return outcome
    }

    private fun readStorageOnce(
        onWritable: ((Long, List<org.whispersystems.signalservice.internal.storage.protos.ManifestRecord.Identifier>, org.whispersystems.signalservice.api.storage.RecordIkm?) -> Unit)?
    ): ContactsReport {
        // Who this account is, so a record describing it can be refused rather than filed as
        // one of its own contacts. Read once per storage read, not per record.
        val credentials = runCatching { account.credentials() }.getOrNull()
        val result = SignalStorageService(
            connection, keys, contacts,
            self = SignalStorageService.Self(
                aci = credentials?.aci,
                pni = credentials?.pni,
                e164 = credentials?.e164
            ),
            identities = { who, key, state ->
                // The account's own record of somebody's key, taken as this device's starting
                // point rather than trusting whatever the server offers first.
                runCatching {
                    SignalDataStore(database, account).aciStore().adoptIdentity(
                        who,
                        key,
                        when (state) {
                            SignalStorageService.IdentityState.Verified ->
                                SignalIdentityKeyStore.AdoptedState.Verified
                            SignalStorageService.IdentityState.Unverified ->
                                SignalIdentityKeyStore.AdoptedState.Unverified
                            SignalStorageService.IdentityState.Default ->
                                SignalIdentityKeyStore.AdoptedState.Default
                        }
                    )
                }.onFailure {
                    // One record, not the run. The rest of the account's contacts are still
                    // read, and the next storage read offers this identity again -- the
                    // manifest is re-read whole every time, with no version check to skip it.
                    Timber.w(it, "signal storage: could not adopt an identity; the next read offers it again")
                }
            },
            onProfileKey = { key ->
                // Only when it has actually changed, so an unchanged account does not rewrite
                // the row on every read.
                val held = runCatching { account.profileKey() }.getOrNull()
                if (held != null && held.contentEquals(key)) {
                    // Said, quietly, so that "we compared them and they agree" can be told
                    // apart from "the record carried no key and nothing was compared". A
                    // check whose silence means two different things is not a check.
                    Timber.i("signal storage: the account's profile key is the one this device holds")
                } else {
                    runCatching { account.saveProfileKey(key) }
                        .onSuccess {
                            Timber.w(
                                "signal storage: the account's profile key has changed; " +
                                    "this device was sending the old one"
                            )
                        }
                        .onFailure { Timber.w(it, "signal storage: could not keep the new profile key") }
                }
            },
            conversationState = { states -> onConversationState(states) },
            accountRecord = { raw, id, pinned ->
                accountRecord = raw to id
                runCatching { onPinnedRead(pinned) }
                // ⚠ Not while a change of ours is waiting to go up. [amendAccount] reads before
                // it writes, and that read carries the value being replaced -- applied, it put
                // the switch back the moment it was turned. The pinned list has the same guard
                // (`signalPinsDirty`); the next read after the write brings the new value.
                if (accountEdit == null) runCatching {
                    org.whispersystems.signalservice.internal.storage.protos.StorageRecord.ADAPTER.decode(raw)
                        .account?.let { onKeepMutedArchivedRead(it.keepMutedChatsArchived) }
                }
            },
            blocked = { people, groups ->
                // Replaces the held list rather than adding to it: a storage read is the
                // account's current answer, and somebody unblocked upstream has to become
                // unblocked here too.
                //
                // ⚠ Which means a read can undo a block made here, and that is said out loud
                // rather than left to be noticed. Signal never faces this: its sync reads and
                // writes in one pass, so a local block goes up as a remote insert while the
                // record it replaced is deleted from the manifest, and the stale record never
                // gets a second chance to be applied. A client that reads and never writes
                // **must** let the account win -- anything else is inventing a resolution the
                // protocol does not have -- so this reports the disagreement instead of
                // resolving it.
                //
                // Not symmetrical, and that is why it is worth a warning rather than a debug
                // line: a block kept too long is an inconvenience somebody can undo, while a
                // block dropped too early delivers messages from somebody they blocked *and*
                // answers with a delivery receipt, which tells that person the phone is on and
                // reading them.
                //
                // The window is narrow by construction: [setBlocked] only writes locally once
                // the account has accepted the legacy blocked-list sync, so this device is
                // never ahead of the primary's *knowledge* -- only, possibly, of the primary's
                // storage record. Closing it properly needs the write path; see
                // docs/DECISION-storage-write.md.
                val blockStore = SignalBlockStore(database)
                val heldBefore = runCatching { blockStore.individuals().mapNotNull { it.aci }.toSet() }
                    .getOrDefault(emptySet())
                val arriving = people.mapNotNull { it.aci }.toSet()
                val dropped = heldBefore - arriving
                if (dropped.isNotEmpty()) {
                    Timber.w(
                        "signal blocked: the account's records do not list %d person(s) this " +
                            "phone had blocked; following the account and unblocking them",
                        dropped.size
                    )
                }

                blockStore.store(people, groups)
                Timber.i("signal blocked: the account's records name %d blocked", people.size)
            }
        ).read(onWritable)
        result.reason?.let { return ContactsReport.ReadRefused(it) }
        // A record this could not use is carried whole, for the screen to say out loud. The
        // whole of this bug was a fetch that dropped two records in three and reported only
        // the one it kept, so "71 from 201" read as a complete answer rather than as the alarm
        // it was.
        return ContactsReport.Read(
            contacts = result.contacts,
            records = result.records,
            pniOnly = result.pniOnly,
            unreadable = result.unreadable,
            unopened = result.unopened,
            notContacts = result.notContacts,
            anonymous = result.anonymous,
            anonymousWithNumber = result.anonymousWithNumber
        )
    }

    /**
     * Asks Signal which of [numbers] are on it, and keeps the ones that are.
     *
     * Separate from [readStorage], which reads people the account already has a record for.
     * This is the only way somebody in the phone's own address book who has never written
     * first can become writable-to.
     *
     * Says what it did as counts, the same as [readStorage], for the screen to word.
     */
    fun discover(numbers: Set<String>): ContactsReport {
        val result = SignalDiscovery(connection, contacts, discovery).read(numbers)
        result.reason?.let { return ContactsReport.LookupRefused(it, result.minutes) }
        if (result.asked == 0) return ContactsReport.AllLookedUp
        // [withoutAci] is nearly all of them, for a linked device: CDSI hands back an account
        // id only where the asker already holds a matching ACI/UAK pair. Carried so it can be
        // said out loud, because "found by phone number" is a different, weaker thing to know
        // about somebody.
        return ContactsReport.Discovered(result.found, result.asked, result.withoutAci)
    }

    /**
     * Whether contact discovery has ever been run on this phone, which only happens when somebody
     * agrees to it -- in setup, or Settings. Nothing looks a number up on its own until then.
     */
    fun discoveryAllowed(): Boolean = runCatching { discovery.submitted().isNotEmpty() }.getOrDefault(false)

    /** Whether the storage service key is here yet. */
    fun storageKeyKnown(): Boolean = runCatching { keys.known() }.getOrDefault(false)

    /**
     * Makes this account's key material if it is the primary and somehow has none.
     *
     * A **linked** device with no storage key has somebody to ask -- the primary, through a
     * KEYS sync request -- and asking is a deliberate act in Settings. A **primary** has
     * nobody, so the same missing key is a dead end rather than a wait: nothing would ever
     * supply it, and every storage read would go on failing quietly for the life of the
     * account.
     *
     * It should already exist: [SignalRegistrar] writes one as part of registering. This is
     * for the one path where it does not -- that write is deliberately not allowed to fail
     * the registration, because the account exists on the server by then and reporting a
     * failure would be worse. This is the other half of that trade, and without it the
     * "recoverable" in that comment is only true in principle.
     *
     * ⚠ Safe **only** because a pool is generated here just for a primary that has none. The
     * storage service is encrypted under a key derived from the pool, so a fresh pool cannot
     * read records written under an older one -- but a primary in this state has never
     * written any, and a linked device (which must keep the exact pool its primary sent) is
     * excluded by the device-id check rather than by hoping the case never arises.
     *
     * @return whether the account now has key material.
     */
    fun ensureAccountKeysForPrimary(): Boolean {
        if (storageKeyKnown()) return true

        val deviceId = runCatching { account.credentials().deviceId }.getOrNull()
        if (deviceId != SignalRegistrar.PRIMARY_DEVICE_ID) {
            // A linked device, or no account at all. Neither may invent key material.
            return false
        }

        val pool = keys.generateForNewAccount() ?: return false
        return runCatching { keys.store(pool) }
            .onSuccess { Timber.w("signal keys: this primary had no key material; generated it") }
            .onFailure { Timber.e(it, "signal keys: could not generate key material for this primary") }
            .getOrDefault(false)
    }

    /** Whether the key a written-out copy is locked with can be derived yet. */
    fun backupKeyKnown(): Boolean = runCatching { keys.poolKnown() }.getOrDefault(false)

    /**
     * The key a written-out copy is locked with, or null before the primary has sent its keys.
     *
     * Derived from the account entropy pool, as Signal derives one -- so it is the same on
     * every device on the account, and a copy written here opens anywhere that can reach it.
     */
    fun messageBackupKey(): ByteArray? =
        runCatching { keys.messageBackupKey(selfAciOrNull().orEmpty()) }.getOrNull()

    /**
     * Asks the primary for the account's keys. Asked once per connection and only while the
     * answer is still missing: it is the account's own key material, and there is no reason
     * to have it sent again once it is here.
     */
    fun requestKeys(): String {
        connection.connect()
        return when (
            val r = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).requestKeys()
        ) {
            is SignalSender.Result.Sent -> "requested"
            is SignalSender.Result.Failed -> r.failure.toString()
        }
    }

    /** Asks the primary for the blocked list. The answer arrives later, through the socket. */
    fun requestBlockedList(): String {
        connection.connect()
        return when (
            val r = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).requestBlockedList()
        ) {
            is SignalSender.Result.Sent -> "requested"
            is SignalSender.Result.Failed -> r.failure.toString()
        }
    }

    /**
     * Sends one message, on this device's own authority. The primary is not in the path.
     *
     * @return the send timestamp, which is also the message's identity.
     * @throws SendRefused with the reason if the send did not happen.
     *
     * A value rather than a sentence. This used to return a human-readable string that the
     * caller pulled the timestamp back out of with a regular expression -- so a change to the
     * wording would have silently stopped messages being filed, with no compiler complaint
     * and no failure at the point of the change.
     */
    fun send(
        recipient: String,
        body: String,
        attachments: List<String> = emptyList(),
        expiresInSeconds: Int = 0,
        expireTimerVersion: Int = 0,
        quote: SignalQuote? = null,
        timestamp: Long = System.currentTimeMillis(),
        /** See [SignalSender.send]. */
        expirationUpdate: Boolean = false,
        styles: List<BodyStyles.Range> = emptyList(),
        viewOnce: Boolean = false
    ): Long {
        val serviceId = org.signal.core.models.ServiceId.parseOrNull(recipient)
            ?: throw IllegalStateException("not a service id: $recipient")
        // Before the connection, not only inside the sender: a body over the limit is refused
        // whatever the network says, and checking it after connecting kept the person waiting
        // half a minute to be told so. [SignalSender.send] keeps the same check as the backstop.
        if (SignalSender.isBodyTooLong(body)) throw SendRefused(SendFailure.TooLong)
        timedConnect()
        return try {
            when (val result = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database, SignalDataStore(database, account), connection, contacts
            ).send(serviceId, body, attachments, expiresInSeconds, expireTimerVersion, quote, timestamp, expirationUpdate, styles, viewOnce)) {
                is SignalSender.Result.Sent -> result.timestamp
                // Typed, so the screen can offer "Send anyway" rather than reprint the
                // reason. See [SafetyNumberChanged].
                // ⚠ The "they have left Signal" mark is **not** done here. It lives in
                // [SignalSender.failed], which every send path goes through -- one-to-one and
                // group alike. Doing it here covered one of them, and a group is exactly where
                // somebody who has left is most likely to be found: nobody writes to them
                // one-to-one any more, which is why they went unnoticed.
                is SignalSender.Result.Failed -> if (result.safetyNumberChanged) {
                    throw com.wanderwildwood.kotozute.repository.SafetyNumberChanged(
                        threadKey = "direct:$recipient",
                        name = runCatching { contacts.nameFor(recipient) }.getOrNull()
                            ?.takeIf { it.isNotBlank() }
                    )
                } else {
                    throw SendRefused(result.failure)
                }
            }
        } finally {
            // The socket is shared and long-lived, so it is not disconnected here; closing is
            // [disconnect]. Nor is the reader lock touched: this sends and requests, it never
            // calls readMessageBatch, so it was never a reader.
            //
            // It used to unlock anyway, which throws IllegalMonitorStateException from a
            // finally -- after the network work had already succeeded. The message went out
            // and then the exception ate the code that files it, so a sent message reached
            // everybody else and never appeared in the sender's own thread.
        }
    }

    /**
     * [SignalConnection.connect] for a send, measured: whether the chat socket was already up,
     * how long the call took, and -- without waiting for it -- when the socket says it is up.
     * The call itself only asks for a connection; the first request waits for it, so a fresh
     * connection's time shows up in whichever stage makes that request, and `socketUpAt` says
     * when it was ready. See [SendTimings].
     */
    private fun timedConnect() {
        val timing = SendTimings.current()
        if (timing == null) {
            connection.connect()
            return
        }
        val wasUp = runCatching {
            connection.authenticated.stateSnapshot ==
                org.whispersystems.signalservice.api.websocket.WebSocketConnectionState.CONNECTED
        }.getOrDefault(false)
        if (wasUp) {
            timing.count(SendTimings.Stage.CONNECT, SendTimings.Count.SOCKET_WAS_UP)
            timing.socketUp()
        }
        connection.connect()
        timing.lap(SendTimings.Stage.CONNECT)
        if (!wasUp) {
            runCatching {
                connection.authenticated.state
                    .filter { it == org.whispersystems.signalservice.api.websocket.WebSocketConnectionState.CONNECTED }
                    .firstElement()
                    .timeout(2, java.util.concurrent.TimeUnit.MINUTES)
                    .subscribe({ timing.socketUp() }, { })
            }
        }
    }

    /**
     * Holds the connection open and files messages as they arrive.
     *
     * Blocks for as long as [keepGoing] says to, so the caller owns the thread.
     *
     * Does **not** close the connection on the way out. The socket is shared and outlives any
     * one pass of this loop: the loop exits on every reconnect, and closing here meant each
     * retry tore down a socket the next retry immediately rebuilt. Closing is [disconnect],
     * called by whoever knows nobody wants it any more.
     */
    fun listen(
        keepGoing: () -> Boolean,
        events: SignalEvents,
        onNamesLearned: () -> Unit = {},
        onBatch: (String) -> Unit
    ) {
        socketReader.lock()
        try {
        connection.connect()
        SignalReceiver(
            database, account, SignalDataStore(database, account), connection,
            SignalNetworkConfig.currentCertificateValidator(), attachmentsFor(connection),
            contacts, blocks, keys, StoreEvents(events, onNamesLearned),
            placeholders(), build()
        ).listen(keepGoing) { r ->
            onBatch("envelopes=${r.envelopes} decrypted=${r.decrypted} failed=${r.failed} stored=${r.stored}")
        }
        } finally {
            socketReader.unlock()
        }
    }

    /**
     * Where to send word that somebody's number changed, once there is anybody listening.
     *
     * A field rather than a constructor argument because [contacts] outlives any one listen:
     * the store is built once and the events wrapper is built per connection, so the store
     * cannot hold a reference to it. Null while nothing is listening, which is the right answer
     * -- a number learned during a one-off storage read with no conversation on screen has
     * nobody to tell.
     */
    @Volatile
    private var onNumberChanged: ((aci: String, from: String, to: String) -> Unit)? = null

    /**
     * The name somebody is shown by has changed. Set by the repository, which keeps the
     * conversation titles; unlike [onNumberChanged] it matters with nobody listening, since a
     * title is read later, so it is a plain field that is always set.
     */
    @Volatile
    var onShownNameChanged: (serviceId: String, from: String, to: String) -> Unit = { _, _, _ -> }

    /** Names for the people on the other end, from the primary's contacts sync. */
    internal val contacts: SignalContactStore by lazy {
        SignalContactStore(
            database,
            onNumberChanged = { aci, from, to ->
                // Blocked people are skipped for the same reason as a name change: a blocked
                // person should not be able to put a line into a conversation, even a line about
                // themselves. Read through `blocks`, not `contacts`, so this never re-enters the
                // store that is mid-write.
                if (!runCatching { blocks.isBlocked(aci, from) }.getOrDefault(false)) {
                    onNumberChanged?.invoke(aci, from, to)
                }
            },
            onNameChanged = { serviceId, from, to -> onShownNameChanged(serviceId, from, to) }
        )
    }

    /** The account's blocked list, as the primary last sent it. */
    internal val blocks: SignalBlockStore by lazy { SignalBlockStore(database) }

    /** The account's own keys; see [SignalKeyStore] for why they are kept where they are. */
    internal val keys: SignalKeyStore by lazy { SignalKeyStore(database) }

    /** What contact discovery has already asked about; see [SignalDiscoveryStore]. */
    internal val discovery: SignalDiscoveryStore by lazy { SignalDiscoveryStore(database) }

    /**
     * A group's name and members, fetched from the server using the master key a message
     * carried. Null when it cannot be had -- a group whose details are unavailable should
     * still receive messages.
     */
    internal fun groupFor(masterKey: ByteArray): SignalGroups.Group? =
        runCatching { SignalGroups(connection, account, contacts).fetch(masterKey) }.getOrNull()

    /** A peer's safety number and trust level, or null if they are unknown to the store. */
    internal fun identityFor(aci: String): SignalIdentityKeyStore.Identity? = runCatching {
        val self = org.signal.core.models.ServiceId.parseOrNull(account.credentials().aci)
            ?: return@runCatching null
        SignalIdentityKeyStore(database, ProtocolDatabase.ACCOUNT_ID_TYPE_ACI)
            .identityFor(aci, self)
    }.getOrNull()

    /**
     * Trusts the key already on file for somebody, and throws away the sessions built on the
     * old one.
     *
     * ⚠ The second half was missing, and Signal's own comment says why it matters: when
     * `saveIdentity` reports NO_CHANGE it archives the sessions anyway, because they "appear
     * to be out of sync". NO_CHANGE is **always** our case -- this device already holds the new
     * key, stored untrusted, and accepting only promotes it -- so the sessions here are always
     * the ones built against the key that was replaced.
     *
     * Left in place, accepting made sends allowed again and left them going out over a ratchet
     * the other end had already moved off: refused, or arriving undecryptable, with the app
     * showing the safety number as settled.
     *
     * Every device of theirs, not just the primary: upstream archives the sibling sessions too
     * (`archiveSiblingSessions`), and a person's other devices were negotiated against the same
     * identity. [SignalAccountDataStore.archiveSession] clears the sender-key sharing with each,
     * which is upstream's third step.
     */
    fun acceptIdentity(aci: String): Boolean = runCatching {
        val accepted = SignalIdentityKeyStore(database, ProtocolDatabase.ACCOUNT_ID_TYPE_ACI)
            .acceptIdentity(aci)
        if (accepted) {
            val store = SignalDataStore(database, account).aciStore()
            // ⚠ The whole point of archiving here is the *siblings*. If they cannot be
            // enumerated, only the primary's session is retired, and accepting reports
            // success while sending resumes over a ratchet the other end has moved off --
            // which is exactly the fault this archiving was added to fix. It cannot be
            // repaired from here, so it is said out loud rather than defaulted away.
            val siblings = runCatching { store.getSubDeviceSessions(aci) }
                .onFailure {
                    Timber.w(
                        it,
                        "signal identity: could not list the other devices' sessions; " +
                            "accepting may leave sessions built on the key that was replaced"
                    )
                }
                .getOrDefault(emptyList())
            val devices = listOf(SignalSessionStore.PRIMARY_DEVICE_ID) + siblings
            devices.distinct().forEach { deviceId ->
                runCatching {
                    store.archiveSession(
                        org.signal.libsignal.protocol.SignalProtocolAddress(aci, deviceId)
                    )
                }.onFailure { Timber.w(it, "signal identity: could not archive a session after accepting") }
            }
            Timber.i(
                "signal identity: accepted a changed key and archived %d session(s) built on the old one",
                devices.distinct().size
            )
        }
        accepted
    }.getOrDefault(false)

    /**
     * Known, with a key, named, for the status line to word. Names come from profiles. Null
     * where the store will not answer, and the line then says nothing about contacts at all.
     */
    fun contactCounts(): SignalRepository.ContactCounts? = runCatching {
        val c = contacts.counts()
        SignalRepository.ContactCounts(
            known = c.known,
            withProfileKey = c.withProfileKey,
            named = c.named,
            withUsername = c.withUsername,
            nameless = c.nameless
        )
    }.getOrNull()

    /**
     * Marks one person's row as differing from the account's copy. See
     * [SignalContactStore.rotateStorageId]; nothing pushes it yet.
     */
    fun rotateStorageId(serviceId: String) = contacts.rotateStorageId(serviceId)

    fun rotateStorageIdForGroup(groupId: String) = contacts.rotateStorageIdForGroup(groupId)

    /** Rows the account has not been told about. Read only; nothing here writes them up. */
    internal fun needingStoragePush(): List<SignalContactStore.Pending> = contacts.needingStoragePush()

    /** The name known for a service id, or null. */
    fun contactName(aci: String): String? = runCatching { contacts.nameFor(aci) }.getOrNull()

    /** See [SignalContactStore.nicknamed]. */
    fun nicknamed(): Map<String, String> = runCatching { contacts.nicknamed() }.getOrDefault(emptyMap())

    /** See [SignalContactStore.nicknameFor]. */
    internal fun nicknameFor(serviceId: String): SignalContactStore.Nickname? = contacts.nicknameFor(serviceId)

    /**
     * See [SignalContactStore.setNickname]; marked for the account in the same breath, as
     * upstream's `setNicknameAndNote` rotates the storage id.
     */
    internal fun setNickname(serviceId: String, nickname: SignalContactStore.Nickname): Boolean =
        contacts.setNickname(serviceId, nickname).also { if (it) contacts.rotateStorageId(serviceId) }

    /** The number known for one service id, or null. */
    fun contactNumber(aci: String): String? = runCatching { contacts.numberFor(aci) }.getOrNull()

    /** The service id known for a number, or null. */
    fun contactAciForNumber(e164: String): String? =
        runCatching { contacts.aciForNumber(e164) }.getOrNull()

    /** The account id a phone-number identity belongs to, where the account has said so. */
    fun contactAciForPni(pni: String): String? =
        runCatching { contacts.aciForPni(pni) }.getOrNull()

    /** Every name known, for renaming threads in one pass after a sync. */
    fun contactNames(): Map<String, String> = runCatching { contacts.all() }.getOrDefault(emptyMap())

    /**
     * Everyone the primary has told us about: service id, number and name, named or not.
     * This is the whole of a linked device's directory -- there is no lookup of its own.
     */
    internal fun contactDirectory(): List<SignalContactStore.Contact> =
        runCatching { contacts.everyone() }.getOrDefault(emptyList())

    /** Asks the primary for the account's settings; the answer arrives through the socket. */
    fun requestConfiguration(): String {
        connection.connect()
        return when (
            val r = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).requestConfiguration()
        ) {
            is SignalSender.Result.Sent -> "requested"
            is SignalSender.Result.Failed -> r.failure.toString()
        }
    }

    /** Asks the primary for its contacts. The answer arrives later, through the socket. */
    fun requestContacts(): String {
        connection.connect()
        return try {
            when (val r = SignalSender(
                SignalNetworkConfig.configuration(), SignalNetworkConfig.USER_AGENT, account, database,
                SignalDataStore(database, account), connection, contacts
            ).requestContactsSync()) {
                is SignalSender.Result.Sent -> "requested"
                is SignalSender.Result.Failed -> r.failure.toString()
            }
        } finally {
            // The socket is shared and long-lived, so it is not disconnected here; closing is
            // [disconnect]. Nor is the reader lock touched: this sends and requests, it never
            // calls readMessageBatch, so it was never a reader.
            //
            // It used to unlock anyway, which throws IllegalMonitorStateException from a
            // finally -- after the network work had already succeeded. The message went out
            // and then the exception ate the code that files it, so a sent message reached
            // everybody else and never appeared in the sender's own thread.
        }
    }

    /**
     * Bound to a connection because downloading needs one, and a connection is per-operation
     * here rather than a long-lived singleton.
     */
    private fun attachmentsFor(connection: SignalConnection) =
        SignalAttachments(context) { connection.messageReceiver }

    /**
     * Fetches an attachment from a pointer kept on a message row, for a retry.
     *
     * See the note in `SignalReceiver.withAttachments` on why the pointer is kept at all:
     * three immediate attempts do not cover a phone with no usable connection for the length
     * of one batch, and without this the message says "not downloaded" until the CDN copy
     * expires.
     *
     * @return the id to record, or null if it still could not be had.
     */
    fun downloadAttachment(pointerBytes: ByteArray): String? {
        connection.connect()
        val pointer = runCatching {
            org.whispersystems.signalservice.internal.push.AttachmentPointer.ADAPTER
                .decode(pointerBytes)
        }.getOrElse {
            // A pointer this build cannot parse will not become parseable, so this is not a
            // failure to retry -- it is one to stop retrying.
            Timber.w(it, "signal attachment: a kept pointer could not be read back")
            return null
        }
        return attachmentsFor(connection).download(pointer)
    }

    /**
     * Removes the bytes behind attachments whose message is gone.
     *
     * Needs no connection: it only deletes files. See [SignalAttachments.forget] for why this
     * had to exist -- without it a disappearing message lost its words and kept its picture.
     */
    fun forgetAttachments(ids: List<String>): Int =
        SignalAttachments(context) { throw IllegalStateException("no network needed to forget") }
            .let { store -> ids.count { id -> store.forget(id) } }

    /**
     * Deletes every attachment file no message names any more.
     *
     * The backstop behind [forgetAttachments], which deletes by name and so depends on the
     * name having survived. See [SignalAttachments.forgetAbandoned] -- and note the warning
     * there: [known] must be **every** id, because this deletes what is not in it.
     */
    fun forgetAbandonedAttachments(known: Set<String>): Int =
        SignalAttachments(context) { throw IllegalStateException("no network needed to forget") }
            .forgetAbandoned(known)

    /**
     * Files an attachment that came from an import rather than from the network, returning
     * the id to record on the message, or null if it could not be kept.
     *
     * The id becomes the filename, so it is built from the export's own name with anything
     * that is not a plain filename character removed -- the same shape the download path
     * produces, because the reader ends up in one attachment store either way.
     */
    fun keepImportedAttachment(name: String, open: () -> java.io.InputStream): String? {
        val safe = name.map { if (it.isLetterOrDigit() || it == '.' || it == '_' || it == '-') it else '_' }
            .joinToString("")
            .takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: return null
        // A name that was already a plain one is kept exactly. It matters for a copy whose
        // file is named by the attachment id the messages already hold: renaming it would
        // leave every one of those rows pointing at a file that is now on the phone under a
        // name nothing asks for. A name that had to be changed
        // gets the prefix, so it cannot collide with an id that means something.
        val id = if (safe == name) name else "import-$safe"
        return id.takeIf {
            SignalAttachments(context) { error("no download needed to keep") }.keep(it, open)
        }
    }

    /**
     * Encrypts what older builds left on this phone in the clear: stored attachments, and the
     * media root backup key.
     *
     * Background work, run at start-up and safe to run again; each half finishes or leaves
     * things as they were. See [AttachmentVault.migrateAll] and [MediaRootKeyMove].
     *
     * @return how many attachments are still in the clear afterwards.
     */
    fun sealStorageAtRest(): Int {
        // The key first: it is one row, and it should not wait behind a gallery of pictures.
        // Only where a protocol store already exists -- opening one here would create it, and
        // a phone that has never used Signal has no key to move.
        if (ProtocolStoreKey.exists(context)) {
            runCatching { DesktopLinker.moveMediaRootKey(context, keys) }
                .onFailure { Timber.w(it, "signal link: the media root key could not be moved yet") }
        }
        val attachments = SignalAttachments(context) { error("no download needed to encrypt") }
        if (attachments.storedInTheClear() == 0) return 0
        val summary = attachments.encryptStored()
        Timber.i(
            "signal attachment: encrypted %d stored attachment(s); %d still to do%s",
            summary.done, summary.left, if (summary.stoppedEarly) " (stopped early)" else ""
        )
        return summary.left
    }

    /** Whether attachments are encrypted here and cannot be opened. See [AttachmentSecret.locked]. */
    fun attachmentsLocked(): Boolean = AttachmentSecret.locked(context)

    /**
     * How many encrypted files can never be opened again, their secret being lost for good;
     * 0 when there are none, or when the keystore only refuses for now.
     */
    fun unreadableAttachmentCount(): Int =
        if (AttachmentSecret.lostForGood(context)) SealedFiles.count(context.filesDir) else 0

    /** Removes them; see [AttachmentSecret.startOver]. */
    fun removeUnreadableAttachments(): Boolean = AttachmentSecret.startOver(context)

    /** The bytes of a downloaded attachment, or null if it was never fetched. */
    fun readAttachment(id: String): ByteArray? =
        SignalAttachments(context) { error("no download needed to read") }.read(id)

    /** A downloaded attachment as a stream and its length, or null; the caller closes it. */
    internal fun openAttachment(id: String): AttachmentVault.Opened? =
        SignalAttachments(context) { error("no download needed to read") }.open(id)

    /**
     * Closes the shared socket.
     *
     * Only the thing that knows nobody wants it any more should call this -- which is
     * stopStream(), not the listen loop. The loop exits on every reconnect, and disconnecting
     * there meant each retry tore down a socket another retry was about to rebuild, so the
     * connection spent its life closing and reopening and messages arrived late.
     */
    fun disconnect() = runCatching { connection.disconnect() }.getOrNull()

    /**
     * Gives this account its own profile name.
     *
     * Only a phone that registered an account has anything to do here -- see
     * [SignalProfiles.setOwnName]. Built on the spot rather than held, because it is used once
     * at the end of registration and holding a profiles instance would keep a connection alive
     * for it.
     *
     * @return null on success, or why not, for the screen to word.
     */
    /**
     * Sets this account's About, then asks our other devices to read the profile again --
     * upstream's `MultiDeviceProfileContentUpdateJob` -- so the primary shows it too.
     */
    fun setOwnAbout(about: String, emoji: String): com.wanderwildwood.kotozute.repository.SignalRepository.ProfileNameFailure? {
        connection.connect()
        val failure = SignalProfiles(connection, contacts, account).setOwnAbout(about, emoji)
        if (failure == null) {
            runCatching {
                callSender().sendFetchLatestProfile()
            }.onFailure { Timber.w(it, "signal profile: could not ask our other devices to read it again") }
        }
        return failure
    }

    /** Whether this person's Signal shows a private reply; see [SignalProfiles.showsPrivateReplies]. */
    fun showsPrivateReplies(serviceId: String): Boolean? {
        connection.connect()
        return SignalProfiles(connection, contacts, account).showsPrivateReplies(serviceId)
    }

    /** Whether this person's Signal deletes a group's messages when asked; see [SignalProfiles.deletesGroupMessages]. */
    fun deletesGroupMessages(serviceId: String): Boolean? {
        connection.connect()
        return SignalProfiles(connection, contacts, account).deletesGroupMessages(serviceId)
    }

    /** Whether an administrator has ended this group. Read from what is kept; nothing is asked. */
    fun isGroupEnded(masterKey: ByteArray): Boolean =
        runCatching { GroupSendStateStore(database).isEnded(masterKey) }
            .onFailure { Timber.w(it, "signal groups: could not read whether a group has ended") }
            .getOrDefault(false)

    /**
     * Fetches these people's profiles now, for a conversation that was just opened; see
     * [SignalProfiles.refreshNamesFor]. A changed name is noted through [events] exactly as
     * after a received batch, and for the same people: never somebody blocked.
     *
     * @return how many names were learned. Blocking; throws offline.
     */
    fun refreshNamesFor(serviceIds: Collection<String>, events: SignalEvents): Int {
        if (serviceIds.isEmpty()) return 0
        connection.connect()
        val profiles = SignalProfiles(connection, contacts, account) { aci, from, to ->
            if (!runCatching { blocks.isBlocked(aci, contacts.numberFor(aci)) }.getOrDefault(false)) {
                events.profileNameChanged(aci, from, to)
            }
        }
        return profiles.refreshNamesFor(serviceIds)
    }

    /** A person's About as their profile last said it. */
    fun aboutFor(aci: String): String? = runCatching { contacts.aboutFor(aci) }.getOrNull()

    /** This account's username and number privacy, from its own storage record. */
    fun privacy(): com.wanderwildwood.kotozute.repository.SignalPrivacy? {
        val record = ownAccountRecord() ?: return null
        return com.wanderwildwood.kotozute.repository.SignalPrivacy(
            username = record.username.takeIf { it.isNotBlank() },
            // Unset reads as nobody, as upstream's `PhoneNumberPrivacyValues` has it.
            everybodySeesNumber = record.phoneNumberSharingMode ==
                org.whispersystems.signalservice.internal.storage.protos.AccountRecord.PhoneNumberSharingMode.EVERYBODY,
            findableByNumber = !record.unlistedPhoneNumber
        )
    }

    /**
     * Upstream's `UsernameRepository.reserveUsername` then `confirmUsernameAndCreateNewLink`:
     * candidates from the nickname with numbers Signal's library picks, the first one free
     * reserved, confirmed with a fresh link, and the result written to the account's record
     * so the other devices show it.
     */
    fun setUsername(nickname: String): UsernameOutcome {
        // "name.42" asks for that number, as upstream's discriminator field does; a bare name
        // leaves the number to the library.
        val typed = nickname.trim().removePrefix("@")
        val candidates = runCatching {
            if ('.' in typed) {
                listOf(org.signal.libsignal.usernames.Username.fromParts(
                    typed.substringBeforeLast('.'), typed.substringAfterLast('.'), USERNAME_MIN, USERNAME_MAX
                ))
            } else {
                org.signal.libsignal.usernames.Username.candidatesFrom(typed, USERNAME_MIN, USERNAME_MAX)
            }
        }.getOrElse { return UsernameOutcome.Invalid }
        if (candidates.isEmpty()) return UsernameOutcome.Invalid
        connection.connect()
        val reserved = connection.account.reserveUsername(candidates.map { it.hash })
        val hash = when (reserved) {
            is org.signal.libsignal.net.RequestResult.Success -> reserved.result
            is org.signal.libsignal.net.RequestResult.NonSuccess -> return UsernameOutcome.Taken
            else -> return UsernameOutcome.Failed("$reserved")
        }
        val username = candidates.firstOrNull { it.hash == hash }
            ?: return UsernameOutcome.Failed("the service reserved a name that was not asked for")
        val link = runCatching { username.generateLink() }.getOrElse { return UsernameOutcome.Failed("${it.message}") }
        val confirmed = connection.account.confirmUsername(username, link)
        val handle = (confirmed as? org.signal.network.NetworkResult.Success)?.result
            ?: return UsernameOutcome.Failed("$confirmed")
        val serverId = java.nio.ByteBuffer.allocate(16)
            .putLong(handle.mostSignificantBits).putLong(handle.leastSignificantBits).array()
        amendAccount { r ->
            r.copy(
                username = username.username,
                usernameLink = org.whispersystems.signalservice.internal.storage.protos.AccountRecord.UsernameLink(
                    entropy = okio.ByteString.Companion.run { link.entropy.toByteString() },
                    serverId = okio.ByteString.Companion.run { serverId.toByteString() },
                    color = r.usernameLink?.color
                        ?: org.whispersystems.signalservice.internal.storage.protos.AccountRecord.UsernameLink.Color.UNKNOWN
                )
            )
        }
        Timber.i("signal username: set")
        return UsernameOutcome.Set(username.username)
    }

    /** Upstream's `UsernameRepository.deleteUsernameAndLink`. */
    fun deleteUsername(): Boolean {
        connection.connect()
        val result = connection.account.deleteUsernameHash()
        if (result !is org.signal.libsignal.net.RequestResult.Success) {
            Timber.w("signal username: could not delete: %s", result)
            return false
        }
        amendAccount { it.copy(username = "", usernameLink = null) }
        return true
    }

    /**
     * Upstream's phone-number privacy screen: the server told whether the number finds this
     * account, the profile told whether it gives the number out, and the account's record
     * told both so the other devices agree. Everybody seeing it means findable by it.
     */
    fun setNumberPrivacy(everybodySees: Boolean, findable: Boolean): Boolean {
        val listed = everybodySees || findable
        connection.connect()
        val discoverable = connection.account.setPhoneNumberDiscoverability(listed)
        if (discoverable !is org.signal.libsignal.net.RequestResult.Success) {
            Timber.w("signal privacy: discoverability refused: %s", discoverable)
            return false
        }
        SignalProfiles(connection, contacts, account).setOwnNumberSharing(everybodySees)?.let {
            Timber.w("signal privacy: the profile would not take it: %s", it)
            return false
        }
        amendAccount { r ->
            r.copy(
                phoneNumberSharingMode = if (everybodySees) {
                    org.whispersystems.signalservice.internal.storage.protos.AccountRecord.PhoneNumberSharingMode.EVERYBODY
                } else {
                    org.whispersystems.signalservice.internal.storage.protos.AccountRecord.PhoneNumberSharingMode.NOBODY
                },
                unlistedPhoneNumber = !listed
            )
        }
        runCatching { callSender().sendFetchLatestProfile() }
        return true
    }

    /**
     * Who a username belongs to: upstream's `UsernameRepository.fetchAciForUsername`, over the
     * unauthenticated socket so the lookup is not tied to this account. The username is kept
     * on their row, so the conversation has something to be called before a profile arrives.
     */
    fun findByUsername(text: String): FindOutcome {
        val username = runCatching { org.signal.libsignal.usernames.Username(text.trim().removePrefix("@")) }
            .getOrElse { return FindOutcome.Invalid }
        val result = kotlinx.coroutines.runBlocking {
            connection.unauthenticated.runCatchingWithChatConnection {
                org.signal.libsignal.net.UnauthUsernamesService(it).lookUpUsernameHash(username.hash)
            }
        }
        val aci = when (result) {
            is org.signal.libsignal.net.RequestResult.Success -> result.result ?: return FindOutcome.NotFound
            else -> return FindOutcome.Failed("$result")
        }
        val id = aci.rawUUID.toString()
        runCatching { contacts.store(listOf(SignalContactStore.Contact(serviceId = id, username = username.username))) }
        val title = contacts.nameFor(id) ?: username.username
        return FindOutcome.Found("direct:$id", title)
    }

    /**
     * The devices on this account, their names opened with the account's identity key:
     * upstream's `LinkDeviceRepository.loadDevices`. When each was linked is sealed a
     * different way and is left out; when each was last seen is enough to know one.
     */
    fun devices(): List<com.wanderwildwood.kotozute.repository.SignalDevice>? {
        connection.connect()
        val result = kotlinx.coroutines.runBlocking {
            connection.authenticated.runCatchingWithChatConnection {
                org.signal.libsignal.net.AuthDevicesService(it).getDevices()
            }
        }
        val list = (result as? org.signal.libsignal.net.RequestResult.Success)?.result
            ?: return null.also { Timber.w("signal devices: could not list: %s", result) }
        val identity = (protocol as SignalDataStore).aciStore().identityKeyPair
        return list.map { d ->
            val name = runCatching {
                org.signal.core.util.crypto.DeviceNameCipher.decryptDeviceName(
                    org.signal.core.util.crypto.DeviceName.ADAPTER.decode(d.encryptedName), identity
                )?.let { String(it) }
            }.getOrNull()
            com.wanderwildwood.kotozute.repository.SignalDevice(d.id, name.orEmpty(), 0L, d.lastSeen.toEpochMilli())
        }.sortedBy { it.id }
    }

    fun setOwnProfileName(
        given: String,
        family: String
    ): com.wanderwildwood.kotozute.repository.SignalRepository.ProfileNameFailure? =
        SignalProfiles(connection, contacts, account).setOwnName(given, family)

    /**
     * Registering this phone as an account of its own, rather than joining one.
     *
     * Built the same way as [linker] and from the same stores, because the two flows end in
     * the same place: an identity, a set of pre keys, and credentials this device can use.
     * They differ only in how the server is persuaded to issue them.
     */
    fun registrar(): SignalRegistrar = SignalRegistrar(
        SignalNetworkConfig.configuration(),
        SignalNetworkConfig.USER_AGENT,
        account,
        { SignalSignedPreKeyStore(database, it) },
        { SignalKyberPreKeyStore(database, it) },
        io.michaelrocks.libphonenumber.android.PhoneNumberUtil.createInstance(context),
        generateAccountKeys = { keys.generateForNewAccount() },
        onAccountKeys = { pool ->
            // The same derivation the link path and the KEYS sync response go through. A
            // primary makes its pool instead of being given one; from the store's side
            // nothing else about it is different, and a second write path here is how the
            // two would come to disagree about what is kept.
            if (keys.store(pool)) {
                Timber.i("signal register: this account's storage key is derived and kept")
            } else {
                Timber.w("signal register: the generated pool would not derive")
            }
        },
        // Pre-registration restores never touch the socket -- their authorisation came with
        // the locked response -- so the lazily-built authenticated socket is only a
        // constructor argument here.
        svr2 = { enclave ->
            org.whispersystems.signalservice.api.svr.SecureValueRecoveryV2(
                SignalNetworkConfig.configuration(), enclave, connection.authenticated
            )
        },
        onMasterKey = { masterKey ->
            if (!keys.storeMasterKey(masterKey)) {
                Timber.w("signal register: the recovered key would not keep")
            }
        },
        accountEntropyPool = { keys.entropyPool() },
        findableByNumber = { privacy()?.findableByNumber }
    )

    /**
     * Writes back the PIN that lifted a registration lock, to reset its guess count.
     *
     * Upstream's `ResetSvrGuessCountJob` after a restore: SVR2 counts a successful restore as a
     * guess, and when guesses run out it deletes the data -- so an account moved a few times
     * without this would end with a PIN nothing can check. Same PIN, same master key, same
     * enclave; the account is registered by now, so the socket authenticates as it.
     */
    /**
     * Tells libsignal the network changed, so it drops connection attempts made on the old one
     * and starts again -- upstream calls `libsignalNetwork.onNetworkChange()` on every network
     * event. Without it an attempt begun with no network hung until its own timeout, and a
     * reconnect waited out the rest of it after the network was back.
     */
    fun onNetworkChange() {
        runCatching { connection.network.onNetworkChange() }
            .onFailure { Timber.w(it, "signal: could not tell libsignal the network changed") }
    }

    fun resetPinGuesses(reset: SignalRegistrar.PinReset): Boolean {
        connection.connect()
        val response = org.whispersystems.signalservice.api.svr.SecureValueRecoveryV2(
            SignalNetworkConfig.configuration(), reset.enclave, connection.authenticated
        ).setPin(reset.pin, reset.masterKey).execute()
        val ok = response is org.whispersystems.signalservice.api.svr.SecureValueRecovery.BackupResponse.Success
        if (ok) Timber.i("signal register: the PIN's guess count is reset")
        else Timber.w("signal register: could not reset the PIN's guess count: %s", response)
        return ok
    }

    /**
     * The configuration is passed in rather than reached for. `SignalNetworkConfig` still
     * lives in the presentation module -- only because the smoke test that first needed it
     * did -- and this module cannot depend on that one. It belongs down here eventually,
     * along with the trust store it reads off the classpath; that is a move on its own, not
     * something to fold into a linking change.
     */
    internal fun desktopLinker(): DesktopLinker = DesktopLinker(context, connection, account, keys)

    /**
     * The history transfer a link may have left to fetch, wired to this device's own
     * connection. [import] is the repository's import path, so a transferred message and a
     * Desktop-imported one are filed by the same rules.
     */
    internal fun historyTransfer(
        import: (SignalExportSource, (Int) -> Unit) -> SignalRepository.ImportStats
    ): HistoryTransfer = HistoryTransfer(
        store = object : HistoryTransfer.Store {
            override fun pending() = account.historyTransfer()
            override fun saveLocation(linkedAt: Long, cdn: Int, cdnKey: String) =
                account.saveHistoryTransferLocation(linkedAt, cdn, cdnKey)
            override fun finish(linkedAt: Long) = account.finishHistoryTransfer(linkedAt)
        },
        aci = { org.signal.core.models.ServiceId.ACI.parseOrNull(account.credentials().aci) },
        waitForPrimary = {
            // The long poll rides the authenticated socket, so it has to be up. connect() is
            // idempotent; the stream that called this has usually opened it already.
            connection.connect()
            connection.linkDevice.waitForPrimaryDevice()
        },
        download = { cdn, key, into, listener ->
            connection.messageReceiver.retrieveLinkAndSyncBackup(cdn, key, into, listener)
        },
        // No-backup: the file is encrypted, but it is a copy of the whole history and is
        // gone once filed; it has no business in a device backup.
        dir = java.io.File(context.noBackupFilesDir, "history-transfer"),
        import = import
    )

    fun linker(onReadReceipts: (Boolean) -> Unit = {}): DeviceLinker = DeviceLinker(
        SignalNetworkConfig.configuration(),
        SignalNetworkConfig.USER_AGENT,
        account,
        { SignalSignedPreKeyStore(database, it) },
        { SignalKyberPreKeyStore(database, it) },
        onAccountKeys = { pool ->
            // The same derivation the KEYS sync response goes through -- one path, so the two
            // cannot disagree about what is kept.
            if (keys.store(pool)) {
                Timber.i("signal link: the account's storage key came with the link")
            } else {
                Timber.w("signal link: the pool in the provisioning message would not derive")
            }
        },
        onReadReceipts = onReadReceipts
    )

    /**
     * What this store adds to whatever the caller asked for.
     *
     * Three things happen on the way through, and none of them are the caller's business: the
     * account's stored contact list is read the moment its key arrives, names are fetched
     * after a batch that made any fetchable, and receipts go back out over this device's own
     * connection. Everything else is passed straight along.
     *
     * Delegation rather than a pile of lambdas, so the next thing Signal syncs is one method
     * here instead of an argument threaded through four files. See [SignalEvents].
     */
    private inner class StoreEvents(
        private val outer: SignalEvents,
        private val onNamesLearned: () -> Unit
    ) : SignalEvents by outer {

        init {
            // Pointed at whoever is listening, for as long as they are. [contacts] is built
            // once and outlives every connection, so this is the only moment the two can be
            // introduced.
            onNumberChanged = { aci, from, to -> outer.numberChanged(aci, from, to) }
        }

        override fun onKeysLearned() {
            // The key has just arrived: read the account's contact list with it, and let the
            // caller rename its threads if anybody was learned.
            val read = runCatching { readStorage() }
                .onFailure {
                    // The key is kept regardless, which is the point: reading the list is what
                    // failed, not learning the key, and every later read uses the same key
                    // without needing this one to have worked.
                    Timber.w(it, "signal storage: could not read with the key that just arrived")
                }
                .getOrNull()
            Timber.i("signal storage: %s", read ?: "not read")
            onNamesLearned()
            outer.onKeysLearned()
        }

        override fun afterBatch() {
            // Fetch whatever names became fetchable, then let the caller rename its threads --
            // only if something was actually learned, so a quiet batch does not walk the whole
            // thread list for nothing.
            val profiles = SignalProfiles(connection, contacts, account) { aci, from, to ->
                // ⚠ Only for somebody this account can still hear from. Upstream skips a
                // blocked recipient (`RetrieveProfileJob`'s `!recipient.isBlocked`), and the
                // reason is the same one blocking exists for: a blocked person should not be
                // able to put a line into a conversation, even a line about themselves.
                if (!runCatching { blocks.isBlocked(aci, contacts.numberFor(aci)) }.getOrDefault(false)) {
                    outer.profileNameChanged(aci, from, to)
                }
            }
            if (profiles.refreshMissingNames() > 0) onNamesLearned()
            outer.afterBatch()
        }

        override fun sendDeliveryReceipt(to: String, timestamps: List<Long>): Boolean =
            this@SignalStore.sendDeliveryReceipt(to, timestamps)

        override fun retryOwedReceipts(): Int = this@SignalStore.retryOwedReceipts()

        override fun pniRotationOwed(owed: Boolean) = onPniRotationOwed(owed)

        override fun sendRetryReceipt(
            to: String,
            error: org.signal.libsignal.protocol.message.DecryptionErrorMessage,
            groupId: ByteArray?
        ) {
            this@SignalStore.sendRetryReceipt(to, error, groupId)
        }

        override fun resend(to: String, sentTimestamp: Long): SignalEvents.Resend =
            this@SignalStore.resend(to, sentTimestamp)

        override fun resendWithSenderKey(to: String, sentTimestamp: Long): SignalEvents.Resend =
            this@SignalStore.resend(to, sentTimestamp, withSenderKey = true)

        override fun retryOwedResends(): Int = this@SignalStore.retryOwedResends()
    }

}

// Upstream's `UsernameState` limits on the nickname part.
private const val USERNAME_MIN = 3
private const val USERNAME_MAX = 32
