package com.wanderwildwood.kotozute.repository

import com.wanderwildwood.kotozute.signal.BridgeMessage
import com.wanderwildwood.kotozute.model.SignalMessage
import com.wanderwildwood.kotozute.model.SignalThread
import io.reactivex.Observable
import io.realm.RealmResults

/**
 * Signal, reached by this phone as a device on the account.
 *
 * Receiving degrades softly: while Signal is unreachable, messages queue on its servers and
 * arrive when the connection comes back. Sending fails hard -- there is no offline queue,
 * because a message the user believes they sent and which never arrives is worse than a
 * composer that plainly refuses. [ConnectionState] is what the UI uses to say so.
 */
interface SignalRepository {

    data class ConnectionState(
        /** This phone is on the account: linked to it, or registered as it. */
        val configured: Boolean,
        /**
         * The same fact, under the name every screen already used for it. Kept while the
         * two could differ -- a phone could be linked and still reaching Signal through a
         * bridge -- and now they cannot.
         */
        val linkedDirectly: Boolean = false,
        /**
         * Envelopes that arrived and could not be decrypted, and are being kept in case a
         * fix can read them. Surfaced because a release build logs nothing and this is the
         * one early sign of a message shape the app cannot handle.
         */
        val undecryptable: Int = 0,
        /** Why they would not decrypt, distinct, newest first. Empty when there are none. */
        val undecryptableReasons: List<String> = emptyList(),
        /** Contacts known, how many carry a profile key, how many are named. Diagnostic. */
        val contactCounts: ContactCounts? = null,
        /** What became of the copies of sends from the account's other devices. Diagnostic. */
        val sentCopies: SentCopyCounts? = null,
        /** Which way this phone's group sends went. Diagnostic. */
        val groupRoutes: GroupRouteCounts? = null,
        /** The messages that would not decrypt, split by whose they were. Diagnostic. */
        val unread: UnreadCounts? = null,
        val enabled: Boolean,
        /** This phone's own connection to Signal is up. */
        val signalConnected: Boolean,
        /**
         * The socket is reaching for the server right now.
         *
         * Only meaningful while [signalConnected] is false, and it is the difference between
         * "not yet" and "not at all". Every launch starts disconnected; a screen that cannot
         * tell the two apart tells everyone their phone is broken once per launch.
         */
        val connecting: Boolean = false,
        val lastSyncedAt: Long,
        val error: String? = null,
        /**
         * Why the server refuses this device, or null if it does not.
         *
         * Separate from [error], which is whatever the last read threw and is usually a
         * transient network string nobody should be shown. This one is permanent until its
         * owner acts, and is the only thing worth interrupting them about: everything else
         * recovers on its own.
         */
        val rejected: String? = null,
        /**
         * The server says the account's primary has not been seen for a long time. Linked
         * devices only. The warning that comes before this phone is unlinked for it.
         */
        val primaryIdle: Boolean = false,
        /** Signal's status check says Signal itself is down, rather than this phone offline. */
        val serviceOutage: Boolean = false,
    ) {
        /** Only then may the composer offer to send. */
        val canSend: Boolean get() = enabled && signalConnected
    }

    /**
     * The contact store in numbers, for the status line. Names come from profiles, so these
     * are the only way to tell "nobody has shared a profile key" from "the fetch is broken".
     */
    data class ContactCounts(
        val known: Int,
        val withProfileKey: Int,
        val named: Int,
        val withUsername: Int,
        /** Neither a name, a number, nor a username: nothing to show but "Unknown". */
        val nameless: Int
    )

    /**
     * What became of the copies of the account's own sends that its other devices hand this
     * phone (`SyncMessage.Sent`). Counts and one short machine reason only: never what a
     * message said, nor who it went to.
     *
     * The receive path has several places where a copy can end without a row, each correct on
     * its own and each silent in a release build. This is how a missing copy says which.
     */
    data class SentCopyCounts(
        /** Copies that arrived and opened. */
        val seen: Int,
        /** Handed to the conversation list and kept. */
        val filed: Int,
        /** Ended on purpose: a recipient update, a timer change, a delete and the like. */
        val notMessages: Int,
        /** Threw on the way, and kept to be processed again. */
        val held: Int,
        /** Ended without a row and not on purpose. */
        val refused: Int,
        /** Why the last copy was held or refused, as a short machine reason, or blank. */
        val lastReason: String,
        /** When that was, or 0. */
        val lastAt: Long
    )

    /** How the last reset of a session with one of our own devices ended. */
    enum class SelfReset {
        /** None yet. */
        NONE,

        /** Archived, and the null message that starts a fresh session went. */
        SENT,

        /** Archived; the null message waits, as one went within the hour. */
        NOT_DUE,

        /** Archived; the null message did not go, and is tried again. */
        FAILED
    }

    /**
     * The messages that would not decrypt, split into the account's own other devices and other
     * people, with what was done about each. Counts, a device number, an exception's class and
     * times only: never what a message said, nor who sent it.
     */
    data class UnreadCounts(
        /** Kept envelopes from our own other devices. */
        val ownKept: Int = 0,
        /** Kept envelopes from anybody else, or from nobody this phone can name. */
        val othersKept: Int = 0,
        /** Failures from our own devices since this was first counted. */
        val ownNew: Int = 0,
        /** Failures from other people since this was first counted. */
        val othersNew: Int = 0,
        /** The device id of the last of our own devices to send one, or 0. */
        val lastOwnDevice: Int = 0,
        /** The exception's class for that one. */
        val lastOwnReason: String = "",
        val lastOwnAt: Long = 0L,
        /** How the last reset of a session with one of our own devices ended. */
        val reset: SelfReset = SelfReset.NONE,
        val resetAt: Long = 0L,
        /** Retry receipts sent to other people, and failures from them that were not asked about. */
        val receiptsSent: Int = 0,
        val receiptsNotSent: Int = 0,
        /** The exception's class for the last failure from somebody else. */
        val lastOtherReason: String = "",
        val lastOtherAt: Long = 0L
    ) {
        val any: Boolean get() = ownKept + othersKept + ownNew + othersNew > 0
    }

    /**
     * Which way this phone's group sends really went, counted after the library answered.
     * Counts and one short machine reason only: never what a message said, nor who it went to.
     */
    data class GroupRouteCounts(
        /** Sends where every member reached went by sender key. */
        val bySenderKey: Int,
        /** Sends where everybody went one by one. */
        val oneByOne: Int,
        /** Sends with some members each way. */
        val split: Int,
        /** Devices newly handed our sender key. */
        val keysHandedOut: Int,
        /** Times our sender key for a group was replaced. */
        val rotations: Int,
        /** Why the last send that was not wholly by sender key went one by one, or blank. */
        val lastReason: String,
        /** When that was, or 0. */
        val lastAt: Long
    ) {
        val sends: Int get() = bySenderKey + oneByOne + split
    }

    fun isConfigured(): Boolean

    /**
     * The SOCKS proxy setting in [com.wanderwildwood.kotozute.util.Preferences] changed: every
     * Signal connection is moved onto it (or off it) without restarting the app. Returns at
     * once; the sockets reconnect on their own.
     */
    fun proxyChanged()

    fun unpair()

    fun setEnabled(enabled: Boolean)

    /**
     * Links this phone to a Signal account as a secondary device.
     *
     * Blocks until the exchange finishes or the code expires, so the caller owns the thread.
     * [onUrl] is called once, as soon as there is something to show -- the wait after that is
     * a person picking up their other phone, so showing the code late wastes the window.
     *
     * @return what happened, or null if nothing came back before the code expired.
     */
    fun linkDevice(deviceName: String, onUrl: (String) -> Unit): Link?

    /** How linking ended. */
    sealed interface Link {
        data class Linked(val deviceId: Int) : Link
        data class Failed(val failure: LinkFailure) : Link
    }

    /**
     * The message history the primary transfers after a link, when its owner chose "Transfer
     * message history" on it. Runs by itself after linking and again at each start until it
     * finishes; this is only for saying where it has got to.
     */
    sealed interface HistoryTransfer {
        /** Nothing to transfer: the primary was not asked to, or it is long finished. */
        data object None : HistoryTransfer

        /** Waiting for the other phone to say where it put the history. */
        data object Waiting : HistoryTransfer

        /** Fetching it. [percent] is 0 to 100. */
        data class Downloading(val percent: Int) : HistoryTransfer

        /** Filing it. [messages] is how many have been taken in so far. */
        data class Importing(val messages: Int) : HistoryTransfer

        /** Finished; [stats] in the same terms as a Desktop import's. */
        data class Done(val stats: ImportStats) : HistoryTransfer

        /** The other phone decided not to send it after all. */
        data object Declined : HistoryTransfer

        /** It came, and it cannot be read; or it never came and will not now. Nothing kept. */
        data object Unusable : HistoryTransfer

        /** Interrupted (usually the network); it carries on at the next start. */
        data object Later : HistoryTransfer
    }

    /** Where the history transfer is, and again whenever that changes. */
    fun historyTransfer(): Observable<HistoryTransfer>

    /** Why linking failed, as a kind the screen words in the reader's language. */
    sealed interface LinkFailure {
        /** Every code expired with nobody having scanned one. */
        data object NotScanned : LinkFailure

        /** Something came back, and it would not decrypt. */
        data object Undecryptable : LinkFailure

        /** The message named no provisioning code, so the server has no reason to trust it. */
        data object NoProvisioningCode : LinkFailure

        /** The account has no phone number, and this app cannot be linked to one like that. */
        data object NoPhoneNumber : LinkFailure

        /** The server refused the device; [detail] is its answer, as it gave it. */
        data class Refused(val detail: String) : LinkFailure

        /** The exchange threw; [detail] is its own text, or its type where it had none. */
        data class Unexplained(val detail: String) : LinkFailure
    }

    /**
     * Where a registration has got to.
     *
     * The session id travels with it rather than living in the repository, so abandoning half
     * way leaves nothing behind and a rebuilt screen can carry on where it was.
     */
    sealed interface Registration {
        data class NeedsCaptcha(val sessionId: String) : Registration
        data class CodeSent(val sessionId: String) : Registration
        data class Registered(val e164: String) : Registration

        /**
         * The number has a registration lock, and its Signal PIN can lift it. [triesRemaining]
         * is null until a PIN has been tried and refused.
         */
        data class NeedsPin(val sessionId: String, val days: Long, val triesRemaining: Int?) : Registration
        data class Failed(val failure: RegistrationFailure) : Registration
    }

    /**
     * Why a registration step failed, as a kind the screen words in the reader's language.
     *
     * A `detail` is what the server or the library said, passed on as it is: the step names
     * which request it was, and the detail is the only record of why.
     */
    sealed interface RegistrationFailure {
        /** Not a number this can register; see `E164Numbers`. */
        data object NotANumber : RegistrationFailure

        /** The session opened, and the server will not send a code yet. */
        data object NoCodeYet : RegistrationFailure

        data class CouldNotStart(val detail: String) : RegistrationFailure

        /** The captcha was taken, and the server still will not send a code. */
        data object CaptchaAcceptedNoCode : RegistrationFailure

        data class CaptchaRefused(val detail: String) : RegistrationFailure

        data class CodeNotSent(val detail: String) : RegistrationFailure

        /** The code was refused: with the server's answer, or null where it said "not verified". */
        data class CodeRefused(val detail: String?) : RegistrationFailure

        /** The account's root key could not be made, so nothing was sent. */
        data object NoKeyMaterial : RegistrationFailure

        /** The number has a registration lock with about [days] left to run. */
        data class Locked(val days: Long) : RegistrationFailure

        /**
         * Becoming the main device needs keys this link never received -- the account key or
         * the phone-number identity, which older primaries did not send. Linking again fixes it.
         */
        data object MainNeedsRelink : RegistrationFailure

        /** Signal did not accept the password made from this link's account key. */
        data object AccountKeyRefused : RegistrationFailure

        /**
         * Signal holds no PIN data for this number -- never set, or deleted after too many
         * wrong guesses -- so only waiting out the lock is left.
         */
        data class PinDataMissing(val days: Long) : RegistrationFailure

        /** The PIN could not be checked -- a network or service fault, not a wrong PIN. */
        data class PinCheckFailed(val detail: String) : RegistrationFailure

        data class Refused(val detail: String) : RegistrationFailure

        /** A step came back as something this app does not know. */
        data object Unexpected : RegistrationFailure

        /** A step threw; [detail] is its own text, or its type where it had none. */
        data class Unexplained(val detail: String) : RegistrationFailure
    }

    /**
     * Starts registering [e164] as this phone's own Signal account.
     *
     * ⚠ This takes the number over: Signal allows one primary per number, so any Signal
     * already registered to it is deregistered, along with every device linked to it. The
     * caller must have said so plainly before this is called.
     */
    suspend fun registerBegin(e164: String): Registration

    /** Hands back a captcha solved from Signal's own page. */
    suspend fun registerCaptcha(sessionId: String, token: String): Registration

    /** Asks for the code again, by text or by voice call. */
    suspend fun registerResend(sessionId: String, voice: Boolean): Registration

    /** Submits the code and, if it is right, completes registration. */
    suspend fun registerVerify(sessionId: String, code: String, e164: String): Registration

    /** Lifts a registration lock with the number's Signal [pin], then registers. */
    suspend fun registerPin(sessionId: String, pin: String, e164: String): Registration

    /**
     * Makes this linked phone the account's main device, with no code: Signal accepts a
     * password made from the account key the primary sent at linking. The identity keys stay,
     * so nobody's safety number changes; the old main device and every other linked device are
     * signed out. Upstream: signal-cli `RegistrationManagerImpl.recoverAccount`, and Signal's
     * own re-registration with `deriveRegistrationRecoveryPassword()`.
     */
    suspend fun becomeMainDevice(): Registration =
        Registration.Failed(RegistrationFailure.Unexpected)

    /**
     * Gives the newly registered account its own profile name.
     *
     * The last step of registering, and only of registering: a linked device inherits the
     * primary's profile and must not write over it. Until this runs the account has no
     * profile at all, and everyone it writes to sees a service id rather than a person.
     *
     * Separated from [registerVerify] rather than folded into it because it is the one step
     * that can be retried on its own -- the account already exists by then, so a failure here
     * is worth offering again rather than starting over.
     *
     * @return null on success, or why not, for the screen to word.
     */
    suspend fun registerSetProfileName(given: String, family: String): ProfileNameFailure?

    /** Why this account's name did not save. */
    sealed interface ProfileNameFailure {
        /** There is no account on this phone yet. */
        data object NoAccount : ProfileNameFailure

        /** The account has no service id yet. */
        data object NoServiceId : ProfileNameFailure

        /** The account holds no profile key. */
        data object NoProfileKey : ProfileNameFailure

        /** The account's profile key is there and will not load. */
        data object ProfileKeyUnreadable : ProfileNameFailure

        /** No given name, which Signal takes to mean no name at all. */
        data object NoGivenName : ProfileNameFailure

        /** The server would not take it; [detail] is its answer, as it gave it. */
        data class Refused(val detail: String) : ProfileNameFailure

        /** The write threw; [detail] is its own text, or its type where it had none. */
        data class Unexplained(val detail: String) : ProfileNameFailure
    }

    /**
     * Whether this phone is the account's **primary** device rather than a linked one.
     *
     * Local and cheap -- it reads the stored device id and asks the network nothing, unlike
     * [account], which throws when Signal cannot be reached. A settings screen has to be able
     * to draw itself with no connection.
     *
     * Only a primary may write the account's profile: a linked device inherits one the
     * primary already wrote and has no business replacing it.
     */
    fun isPrimaryDevice(): Boolean

    /** The other devices on this account, or null when the list could not be read. Primary only. */
    suspend fun linkedDevices(): List<SignalDevice>?

    /** Adds a device (Signal Desktop, say) from the `sgnl://linkdevice` text its QR code holds. Primary only. */
    suspend fun addLinkedDevice(link: String): AddDeviceResult

    /** Unlinks one of the other devices. False when it could not be done. Primary only. */
    suspend fun removeLinkedDevice(deviceId: Int): Boolean

    /**
     * Recomputes and republishes the connection state.
     *
     * Needed because the state starts as a literal "nothing is configured" and is otherwise
     * only republished by an event -- a link, a sync, a stream change. A device that is
     * itself linked to the account has no such event at startup, so without this every Signal
     * screen would keep offering to connect while messages arrived behind it.
     *
     * Does its work off the calling thread: answering it opens the keystore and an encrypted
     * database, which is not a main-thread question.
     */
    fun refresh()

    /**
     * Records that messages we sent reached, or were read by, the far end.
     *
     * Keyed by the send timestamp, because that is the only identifier a receipt carries --
     * a receipt says "the message you sent at T arrived", and says nothing else about it.
     *
     * @return how many rows changed.
     */
    fun applyReceipts(senderUuid: String, timestamps: List<Long>, read: Boolean): Int

    /**
     * Files messages that arrived some other way than the sync -- the device's own live
     * stream.
     *
     * The same storage path the sync uses, on purpose. Threads, previews, reactions and
     * expiry all key off the same rules, so a second writer with its own idea of them would
     * produce a second set of threads beside the real ones.
     *
     * @return how many were new.
     */
    fun ingest(messages: List<BridgeMessage>): Int

    /** Pulls everything after our cursor. Safe to call repeatedly; it is idempotent. */
    fun syncNow(): Int

    /**
     * Whether this phone is level with what the server was holding.
     *
     * False means the catch-up stopped short -- a dropped connection part-way through a
     * backlog, or a page that failed. Nothing is lost, because the cursor only advances over
     * what actually landed, but the phone is behind and should come back for the rest rather
     * than wait out the next round.
     *
     * ⚠ It is an answer about the phone, not a record of the last call. While the live stream
     * owns the socket there is no catch-up to run at all, and a flag that only a catch-up could
     * clear would stay false for ever after one failure -- asking for a retry on a phone that
     * was level. A connected stream is drawing level continuously and says so.
     *
     * Its own answer rather than a flag on [ConnectionState]: nine other things publish that
     * object, every one of them with this at its default, so a state change between the sync
     * and the reader would report the opposite of what happened.
     */
    fun lastSyncCaughtUp(): Boolean

    /**
     * Something of this app has just come on screen. Reads the account's stored records if a
     * read was put off while nothing was (upstream `ApplicationContext.onForeground` and
     * `needsSyncOnForeground`). Returns at once; the read is off the caller's thread.
     */
    fun onAppForegrounded()

    /** Holds the account's event stream open, reconnecting as needed. */
    fun startStream()
    fun stopStream()

    /**
     * [attachments] are RFC 2397 data URIs. Returns the Signal timestamp.
     *
     * [quoteTs] is the sent timestamp of a message in this thread being replied to, or 0.
     * Signal names a quoted message by that timestamp and its author; the author, text and
     * attachment are looked up here, so a caller only has to say which message.
     */
    fun send(
        threadKey: String,
        body: String,
        attachments: List<String> = emptyList(),
        quoteTs: Long = 0L,
        /** Bold, italic, spoilers and the rest, as the data layer's `BodyStyles.encode` writes them. */
        stylesJson: String = "",
        /** The picture may be opened once by each person it reaches. */
        viewOnce: Boolean = false,
        /** The group [quoteTs] is a message in, when this answers it privately; blank otherwise. */
        quoteGroupId: String = ""
    ): Long

    /**
     * The one-to-one conversation a private reply to a message would go to, or null when it
     * cannot be answered that way: our own, not in a group, or from somebody blocked.
     */
    fun privateReplyTo(threadKey: String, outgoing: Boolean, senderUuid: String): String?

    /**
     * Whether the person behind a one-to-one conversation can be shown a private reply. Blocking.
     * Null when it could not be found out.
     */
    fun showsPrivateReplies(threadKey: String): Boolean?

    /**
     * Sends one of our own messages again that did not go -- left on its way by a process
     * that died, or marked not sent. Blocking; throws as [send] does.
     */
    fun resend(messageId: String): Long

    /** Removes one of our own messages that did not go. Does nothing to one that did. */
    fun discardUnsent(messageId: String)

    /**
     * Answers Signal's proof-of-person challenge with a solved captcha ([challenge] from a
     * [SendFailure.ProofRequired], [captcha] from the captcha page), then sends again every
     * message the challenge stopped. Blocking.
     *
     * @return whether the server took the answer; when it did not, nothing is sent.
     */
    fun answerProof(challenge: String, captcha: String): Boolean

    /** A group's members by ACI, with the names to mention them by. Blocking. */
    fun mentionableNames(threadKey: String): Map<String, String>

    /** Deletes one message here and on the account's other devices, for this account only. */
    fun deleteForMe(messageId: String)

    /** Sends a new text for one of this account's messages. Blocking; throws as [send] does. */
    fun edit(messageId: String, body: String): Long

    fun markRead(threadKey: String, upToTs: Long)

    /** Blocking. Returns null if Signal cannot be reached or has no such attachment. */
    fun loadAttachment(id: String): ByteArray?

    /** An attachment as a stream and its length in bytes; whoever receives it closes [stream]. */
    class AttachmentStream(val length: Long, val stream: java.io.InputStream)

    /**
     * [loadAttachment] as a stream, with the same refusals: nothing is held in memory, so a
     * long video can be opened, saved, shared or served without one array of its size.
     * Blocking.
     */
    fun openAttachment(id: String): AttachmentStream?

    /** A view-once picture and its type, for the viewer. */
    class ViewOnceMedia(val bytes: ByteArray, val type: String)

    /**
     * A received view-once message's picture, once: spent in the same call, so null for one
     * already opened here or elsewhere, and for our own. Blocks; not the main thread.
     */
    fun openViewOnce(messageId: String): ViewOnceMedia?

    /**
     * The Signal thread for a phone number, if this account has one. Matching is by
     * phone-number comparison rather than string equality -- the same person is
     * "+15551234567" to Signal and "(555) 123-4567" to the address book.
     */
    fun findThreadForNumber(number: String): SignalThread?

    /** The SMS conversation this Signal thread has been tied to by hand, or null. */
    fun linkedConversationId(threadKey: String): Long?

    /** The Signal thread tied by hand to this SMS conversation, or null. */
    fun linkedThreadKeyFor(conversationId: Long): String?

    /** Tie a Signal thread to an SMS conversation; null unties it. */
    fun linkConversation(threadKey: String, conversationId: Long?)


    /**
     * Display names for the people who sent messages in a thread, keyed by their Signal
     * uuid. Resolved in one pass rather than per drawn row, and only ever needed for a
     * group -- a one-to-one thread already says who it is at the top.
     */
    fun senderNamesFor(threadKey: String): Map<String, String>

    /**
     * Asks for names now because this thread was just opened: the person in a one-to-one
     * thread, or the senders in a group that nobody has a name for. Renames threads when a
     * name arrives. Blocking; never throws.
     *
     * @return how many names were learned, so a screen knows to read its names again.
     */
    fun refreshNamesOnOpen(threadKey: String): Int

    /** [archived] selects which shelf: the inbox, or the archive. */
    fun getThreads(archived: Boolean = false): RealmResults<SignalThread>

    /**
     * Detached copies, readable from any thread.
     *
     * The async results [getThreads] returns need a Looper, and the desktop relay serves
     * each request on a plain worker thread -- the same reason the SMS side has a Sync
     * variant.
     */
    fun getThreadsSnapshot(archived: Boolean = false): List<SignalThread>

    /** The conversations in Deleted, newest delete first. Live, like [getThreads]. */
    fun getDeletedThreads(): RealmResults<SignalThread>

    /** The same, as detached copies. */
    fun getDeletedThreadsSnapshot(): List<SignalThread>

    /**
     * Removes for good the conversations that have been in Deleted for 30 days, through
     * [deleteThread] -- which is also when the other devices are told. Only while Signal is on:
     * telling them needs the account. @return how many went.
     */
    fun purgeDeletedThreads(now: Long = System.currentTimeMillis()): Int

    /**
     * What an import of a Signal export did, in terms a person can check against what they
     * expected to get back.
     */
    data class ImportStats(
        val messages: Int = 0,
        val alreadyPresent: Int = 0,
        val attachments: Int = 0,
        val attachmentsLost: Int = 0,
        val skippedEvents: Int = 0,
        val skippedDeleted: Int = 0,
        val skippedExpired: Int = 0,
        val skippedNoThread: Int = 0,
        val skippedNoAuthor: Int = 0,
        val skippedUnknownGroup: Int = 0
    )

    /** The chosen folder held no Signal export. */
    class NotAnExport : Exception()

    /** The folder holds a backup this app wrote, and the key given does not open it. */
    class WrongBackupKey : Exception()

    /** The folder holds a backup this app wrote and no key was given. */
    class BackupKeyNeeded : Exception()

    /** What an export wrote, and where. */
    data class ExportStats(
        val threads: Int = 0,
        val messages: Int = 0,
        val attachments: Int = 0,
        /** References with no file behind them: never downloaded, or gone since. */
        val missing: Int = 0,
        val folder: String = "",
        /**
         * Digits the reader has to write down, or empty when there are none.
         *
         * Empty for every copy written now: they are locked with a key derived from the
         * account, as Signal derives one (`AccountEntropyPool.deriveMessageBackupKey`), so a
         * copy opens on any device that can reach the account and nothing has to be kept on
         * paper. The field stays because copies written before this exist and are opened by
         * thirty digits, and because a screen that showed a key must be able to show none.
         */
        val key: String = ""
    )

    /**
     * Reads a Signal Desktop "export chat history" folder into this phone's Signal threads.
     *
     * Blocking, and slow: a history is thousands of messages and their pictures. [folder] is
     * what the document picker returned. [onProgress] reports the running count of messages
     * taken in, sparsely.
     *
     * Adds only. A message this phone already holds is left exactly as it is, whether it
     * arrived live or from an earlier run of this, so importing twice -- or importing a
     * window that overlaps what is already here -- changes nothing.
     */
    fun importHistory(folder: String, key: String = "", onProgress: (Int) -> Unit = {}): ImportStats

    /**
     * Asks Signal for the account's contact list. Blocking; returns what happened, for the
     * screen to say.
     */
    fun fetchContactsFromSignal(): ContactsReport

    /**
     * Asks Signal which numbers in this phone's address book are on it. Blocking; returns
     * what happened, for the screen to say.
     *
     * Different question from [fetchContactsFromSignal], which reads the people the account
     * already has a record for. This finds the ones it does not -- anybody in the address
     * book who has never written first, who until now could not be written to at all.
     *
     * ⚠ Sends the address book's numbers, hashed, to Signal's discovery enclave, and the
     * account is charged a quota for numbers it has not asked about before. Runs only when
     * somebody asks.
     */
    fun discoverContactsByNumber(): ContactsReport

    /**
     * What a contact fetch or a number lookup did, as counts and kinds rather than a sentence.
     *
     * ⚠ The counts are the point, not decoration: a fetch that understood a third of the
     * account used to report the same shape of success as one that understood all of it. So
     * everything a reader needs to notice that is carried here whole, and the screen decides
     * only how to say it.
     */
    sealed interface ContactsReport {
        /** This phone is not on an account yet. */
        data object NotLinked : ContactsReport

        /** The primary was asked for the account's keys, and the list follows them. */
        data object Requested : ContactsReport

        /** The address book holds no number to look up. */
        data object NoNumbers : ContactsReport

        /**
         * The account's records were read. [contacts] were kept out of [records]; [pniOnly]
         * of those are known by phone-number identity alone. The rest were skipped:
         * [unreadable] the service would not hand over, [unopened] would not open,
         * [notContacts] held something else, and [anonymous] named no address at all, of
         * which [anonymousWithNumber] still carried a number.
         */
        data class Read(
            val contacts: Int,
            val records: Int,
            val pniOnly: Int = 0,
            val unreadable: Int = 0,
            val unopened: Int = 0,
            val notContacts: Int = 0,
            val anonymous: Int = 0,
            val anonymousWithNumber: Int = 0
        ) : ContactsReport

        /** The records could not be read at all. */
        data class ReadRefused(val why: StorageRefusal) : ContactsReport

        /** [found] of [asked] numbers are on Signal; [withoutAci] by phone number only. */
        data class Discovered(val found: Int, val asked: Int, val withoutAci: Int) : ContactsReport

        /** Nothing was asked, because every number has been asked about before. */
        data object AllLookedUp : ContactsReport

        /**
         * The lookup did not happen. [minutes] is how long the service has said to wait,
         * for [LookupRefusal.BLOCKED] only.
         */
        data class LookupRefused(val why: LookupRefusal, val minutes: Long = 0) : ContactsReport
    }

    /** Why the account's records could not be read. */
    enum class StorageRefusal {
        /** The storage key has not arrived from the primary. */
        NO_KEY,

        /** The service would not issue an auth token. */
        NO_AUTH,

        /** A 404 on the manifest: an account nobody has written records for, not a fault. */
        NOTHING_STORED,

        /** The manifest could not be fetched. */
        MANIFEST_UNREADABLE,

        /** The manifest arrived and would not open -- most likely the wrong key. */
        WRONG_KEY
    }

    /** Why a number lookup did not happen. */
    enum class LookupRefusal {
        /** No number in the set was one the service would take. */
        NO_VALID_NUMBERS,

        /** The service said not to ask again yet, and that time has not passed. */
        BLOCKED,

        /** More new numbers than Signal's own ceiling for one ask. */
        TOO_MANY,

        /** The pairs the ask has to carry could not be read. */
        OWN_RECORDS_UNREADABLE,

        /** The account's lookup quota is spent for now. */
        EXHAUSTED,

        /** The token for earlier lookups and the record of them disagree. */
        TOKEN_OUT_OF_STEP,

        /** The service refused the list itself. */
        NUMBERS_REFUSED,

        /** Anything else that stopped the lookup part way. */
        UNFINISHED
    }

    /**
     * Tops up and rotates this account's own keys if either is owed.
     *
     * One batch of one-time prekeys is published when the device links, and the server hands
     * each out once. Without this they are never replaced, and once they run out every new
     * session opened with this phone is built without them -- silently, and for good.
     */
    fun maintainKeys()

    /**
     * Whether this phone is in the state the fetch exists for, and should say so once.
     *
     * True only where the account is linked, the contact list is empty, and the list has not
     * already been read. That is not a rare corner: it is how every linked device starts,
     * because the sync it asks for on connecting is one a modern Signal no longer answers.
     * Blocking -- it reads the protocol database.
     */
    fun shouldOfferContactFetch(): Boolean

    /**
     * This account's own number, as the phone knows it, or blank.
     *
     * Note to Self and the text conversation somebody has with their own number are the
     * same conversation with themselves, and nothing else links them: the Signal side knows
     * only a service id, and the text side only a number.
     */
    fun selfNumber(): String

    /**
     * Removes this phone's copy of one Signal conversation.
     *
     * ⚠ This is the only copy. Signal gives a linked device no history, so what is here was
     * either received while this phone was linked or imported into it, and no server and no
     * other device will send it again. Nothing about this reaches the Signal account: the
     * other person keeps their copy, and a new message starts the conversation again.
     *
     * @return how many messages went.
     */
    fun deleteThread(threadKey: String): Int

    /**
     * Something done to a person rather than to one of their two conversations.
     *
     * The inbox shows one row for somebody who is on both rails, so archiving, muting,
     * pinning, blocking or deleting from that row has to reach both halves or the row does
     * half of what it says -- archiving took the row away and let the text conversation
     * spring back as a row of its own, muting left half the messages chiming.
     *
     * One place, because three screens ask for it: the thread's details, the list's own
     * menu, and the browser. Three copies of the rule is three chances for them to disagree
     * about what one row means.
     */
    enum class PersonAction {
        ARCHIVE, UNARCHIVE, PIN, UNPIN, MUTE, UNMUTE, UNREAD, BLOCK, UNBLOCK,
        /** To Deleted, or at once when the setting is off: [DeletedFolder.holdsDelete]. */
        DELETE,
        /** Out of Deleted, back to the list whole. */
        PUT_BACK,
        /** The final delete, whatever the setting: "Delete now", or 30 days in Deleted. */
        DELETE_NOW
    }

    /** @return true where it was done; false where nothing could be. */
    fun actOnPerson(threadKey: String, action: PersonAction): Boolean

    /**
     * Whether this device has been given the account's blocked list.
     *
     * Blocking is offered only when it has. Signal syncs the list whole, so a device without
     * one cannot change it without replacing it -- and a button that can only ever refuse is
     * worse than no button.
     */
    fun canBlock(): Boolean

    /** Whether this person is on the account's blocked list, as this device last heard it. */
    fun isBlocked(threadKey: String): Boolean

    /** What a person says about themselves on their profile, emoji first; null for none. */
    fun about(threadKey: String): String?

    /**
     * The name the account owner has given one person, and a note about them -- Signal's
     * Nickname screen. Blank parts mean none. Seen only on this account's own devices.
     */
    data class Nickname(val given: String, val family: String, val note: String)

    /** The nickname held for a one-to-one conversation's person, or null when there is nobody to ask about. */
    fun nickname(threadKey: String): Nickname?

    /**
     * Sets the nickname and note, or with every part blank takes them away; the conversation
     * is called by it at once and it goes up to the account so the other devices follow.
     *
     * @return false when it could not be kept.
     */
    fun setNickname(threadKey: String, nickname: Nickname): Boolean

    /**
     * Sets this account's About and its emoji, keeping everything else on the profile.
     * Blocking; null on success, or why not.
     */
    fun setOwnAbout(about: String, emoji: String): ProfileNameFailure?

    /**
     * The Signal conversation texts to [number] cross to: an existing one, or -- where the
     * account knows that number is on Signal but nobody has written yet -- the one it would
     * be. Null when the number is not known on Signal. Blocking.
     */
    fun signalThreadKeyForNumber(number: String): String?

    /**
     * [signalThreadKeyForNumber], and where that does not know the number, asks Signal's
     * directory about it alone -- for a contact added since the last lookup, whose first
     * conversation is a text one and would otherwise show no way across. Only where contact
     * lookup has been agreed to before. Blocking, and on the network.
     */
    fun signalThreadKeyLookingUp(number: String): String?

    /**
     * This account's own number and ACI as last copied out of the protocol store, or null
     * before the first copy. Never opens the store, so it is safe on the main thread.
     */
    fun selfCached(): Pair<String, String>?

    /** The number a Signal conversation's texts are under, or null when none is known. Blocking. */
    fun smsNumberFor(threadKey: String): String?

    /** This account's username and number privacy, as its record says; null if unread. Blocking. */
    fun privacy(): SignalPrivacy?

    /**
     * Claims a username from [nickname], with a number Signal picks, as upstream does when
     * none is typed. Replaces any username the account had. Blocking.
     */
    fun setUsername(nickname: String): UsernameOutcome

    /** Gives up this account's username. Blocking; false if it could not. */
    fun deleteUsername(): Boolean

    /**
     * Who sees this account's number, and whether it can be found by it. Everybody seeing it
     * means it can be found, as upstream has it. Blocking; false if it could not.
     */
    fun setNumberPrivacy(everybodySees: Boolean, findable: Boolean): Boolean

    /** The person behind a username, as a conversation to open. Blocking. */
    fun findByUsername(username: String): FindOutcome

    sealed interface UsernameOutcome {
        data class Set(val username: String) : UsernameOutcome
        data object Taken : UsernameOutcome
        data object Invalid : UsernameOutcome
        data class Failed(val why: String) : UsernameOutcome
    }

    sealed interface FindOutcome {
        data class Found(val threadKey: String, val title: String) : FindOutcome
        data object NotFound : FindOutcome
        data object Invalid : FindOutcome
        data class Failed(val why: String) : FindOutcome
    }

    /** Marks a person's safety number verified, or clears it. Blocking. False if it could not. */
    fun setVerified(threadKey: String, verified: Boolean): Boolean

    /** A group as its members see it, for its details screen. */
    data class GroupInfo(
        val title: String,
        val description: String,
        /** Members, this account among them, admins marked. */
        val members: List<GroupMember>,
        val pending: List<GroupMember>,
        val requesting: List<GroupMember>,
        val selfAdmin: Boolean,
        /** This account is invited and has not answered. */
        val selfInvited: Boolean,
        val editInfoAdminsOnly: Boolean,
        val addMembersAdminsOnly: Boolean,
        val sendAdminsOnly: Boolean,
        /** OFF, ON or APPROVAL. */
        val link: String,
        /** The invitation link, when there is one. */
        val linkUrl: String?,
        /** An administrator has ended it, for good. Nothing but [title] is known then. */
        val ended: Boolean = false
    )

    data class GroupMember(val aci: String, val name: String, val admin: Boolean = false, val self: Boolean = false)

    /** How a change to a group went. */
    enum class GroupEditResult { DONE, UNNEEDED, NOT_ALLOWED, NOT_A_MEMBER, ENDED, FAILED }

    /** The group [threadKey] is, as the server has it now; null when it could not be read. Blocking. */
    fun groupInfo(threadKey: String): GroupInfo?

    fun renameGroup(threadKey: String, title: String): GroupEditResult
    fun describeGroup(threadKey: String, text: String): GroupEditResult
    /** Adds people; anybody whose profile key this phone lacks is invited instead. */
    fun addToGroup(threadKey: String, acis: List<String>): GroupEditResult
    /**
     * Removes somebody. With [deleteMessages], also asks their Signal to delete the group's
     * messages: only for somebody [whoCannotDeleteGroupMessages] does not name.
     */
    fun removeFromGroup(threadKey: String, aci: String, deleteMessages: Boolean = false): GroupEditResult
    /**
     * Ends the group for everybody, for good; only an administrator may. With [deleteMessages],
     * also deletes its messages here and asks every member's Signal to do the same.
     */
    fun endGroup(threadKey: String, deleteMessages: Boolean): GroupEditResult
    /** Which of these people's Signal cannot delete a group's messages when asked, or could not be asked. Blocking. */
    fun whoCannotDeleteGroupMessages(acis: List<String>): List<String>
    /** Whether [threadKey] is a group an administrator has ended. */
    fun isGroupEnded(threadKey: String): Boolean
    fun setGroupAdmin(threadKey: String, aci: String, admin: Boolean): GroupEditResult
    fun setEditInfoAdminsOnly(threadKey: String, on: Boolean): GroupEditResult
    fun setAddMembersAdminsOnly(threadKey: String, on: Boolean): GroupEditResult
    fun setSendAdminsOnly(threadKey: String, on: Boolean): GroupEditResult
    /** OFF, ON or APPROVAL. */
    fun setGroupLink(threadKey: String, state: String): GroupEditResult
    fun resetGroupLink(threadKey: String): GroupEditResult
    fun answerJoinRequest(threadKey: String, aci: String, approve: Boolean): GroupEditResult
    fun answerGroupInvite(threadKey: String, accept: Boolean): GroupEditResult
    /** Leaves, handing administration to [newAdmin] when this account is the last admin. */
    fun leaveGroup(threadKey: String, newAdmin: String?): GroupEditResult

    /** Asks a poll: a question and 2 to 10 options. Blocking; throws as a send does. */
    fun createPoll(threadKey: String, question: String, multiple: Boolean, options: List<String>): Long

    /** Votes in a poll with this whole selection; empty takes the vote back. Blocking. */
    fun votePoll(messageId: String, options: List<Int>)

    /** Chooses or unchooses one option, as a tap on it does. Blocking. */
    fun togglePollOption(messageId: String, index: Int)

    /** The options this account has chosen in a poll, from the poll as stored. */
    fun pollChosenByMe(pollJson: String): List<Int>

    /** Ends a poll this account asked. Blocking. */
    fun endPoll(messageId: String)

    /** Pins a message in its conversation for [seconds], or until unpinned when 0. Blocking; throws as a send does. */
    fun pinMessage(messageId: String, seconds: Int)

    /** Unpins a message, for everybody in its conversation. Blocking; throws as a send does. */
    fun unpinMessage(messageId: String)

    /** A received voice note was played. Tells the sender, as Signal does, and our devices. */
    fun markListened(messageId: String)

    /** Whether [threadKey] is a message request not yet answered. */
    fun isRequest(threadKey: String): Boolean

    /** Accepts a message request. Blocking; not the main thread. */
    fun acceptRequest(threadKey: String)

    /** Deletes a message request, leaving the group if it is one. Blocking. */
    fun deleteRequest(threadKey: String)

    /** Blocks the person behind a message request. Blocking; throws as [setBlocked] does. */
    fun blockRequest(threadKey: String)

    /**
     * Whether [folder] holds a backup that needs **thirty digits from the person** to open.
     *
     * ⚠ Not "is it sealed". Every backup this app writes is sealed; the ones written since
     * copies were locked to the account open with a key the phone already has, and asking for
     * digits that were never shown is asking for something that does not exist. That is what
     * this used to do -- it answered "is there a header", which is true of both kinds -- and an
     * account-locked backup could not be restored through the UI at all.
     */
    fun needsBackupKeyFromPerson(folder: String): Boolean

    /**
     * Writes this phone's Signal messages into [folder] as an export [importHistory] reads
     * back exactly. Blocking, and slow for the same reason.
     *
     * Signal gives a linked device no history, so once these messages are here the phone is
     * the only place they exist. This is the way out.
     */
    fun exportHistory(folder: String, onProgress: (Int) -> Unit = {}): ExportStats

    /**
     * Someone this account can write to. [threadKey] is where the conversation with them
     * lives, whether or not it has anything in it yet; [name] is never blank, because a row
     * in a list has to say something.
     */
    data class Person(val threadKey: String, val name: String, val number: String)

    /**
     * Everyone Signal knows on this account, whether or not there is a conversation --
     * the recipient list for starting one. The conversation lists exclude the empty ones on
     * purpose; this is the one place they are wanted.
     */
    fun people(): List<Person>

    /**
     * Makes a group on the server and gives back the thread key it will be found under.
     *
     * [memberThreadKeys] are the keys [people] hands out; this account is added by the
     * server and must not be among them. Nothing is said in the group -- the members' own
     * clients learn of it from the first message, which carries the group's key and
     * revision the way every group message does.
     *
     * Throws [GroupNotMade] when it cannot be done, saying which way: an account with no
     * profile on file cannot make a group at all, and that is worth saying plainly rather
     * than failing quietly. The screen words it.
     */
    fun createGroup(title: String, memberThreadKeys: List<String>): String

    /**
     * Threads whose title or messages match [query]. Returns each thread once, with how
     * many of its messages matched and the newest matching body; a thread that matched only
     * by name reports zero.
     */
    fun searchThreads(query: String): List<SignalSearchHit>

    fun getMessagesSnapshot(threadKey: String, limit: Int): List<SignalMessage>

    /**
     * One message in a thread by its timestamp, detached, or null if it is not held.
     *
     * What a quoted reply needs: Signal names what it answers by timestamp, and the answer
     * is usually older than whatever page is on screen.
     */
    fun getMessageAt(threadKey: String, date: Long): SignalMessage?

    /**
     * The name of a group this phone holds a conversation with, or null when it holds none
     * (or has put it in Deleted). Blank for a group whose name is not known.
     */
    fun getGroupTitle(groupId: String): String?

    /**
     * How many unexpired messages this thread holds, so a caller showing only the tail can
     * say whether there is older history behind it.
     */
    fun countMessages(threadKey: String): Int

    /**
     * Archiving a Signal thread only hides it here. Signal has no such notion, so this
     * is not sent anywhere and other devices are unaffected.
     */
    fun setArchived(threadKey: String, archived: Boolean)

    /** "Keep muted chats archived", here and on the account so the other devices agree. */
    fun setKeepMutedArchived(on: Boolean)

    /**
     * Who this phone is signed in as and which devices are on that account. Throws if Signal
     * cannot be reached, so a screen can say so rather than show a blank.
     */
    fun account(): SignalAccount

    /**
     * The safety number for a one-to-one thread and whether the key is still the accepted
     * one. Throws if Signal cannot be reached.
     */
    fun identity(threadKey: String): SignalIdentity

    /**
     * Accepts a contact's changed key, so messages can be sent to them again.
     *
     * Exists because refusing to send to a changed key is only half of what a Signal client
     * owes: the other half is telling someone it happened and letting them decide. Without
     * this the conversation is permanently unsendable, and a changed key is routine -- it is
     * what a reinstall or a new phone produces.
     *
     * @return false if nothing was accepted, so a caller cannot report success wrongly.
     */
    fun acceptIdentity(threadKey: String): Boolean

    /**
     * React to a message, or take a reaction back. [messageId] is this app's own id for the
     * message; the author and timestamp Signal needs are read off the stored row.
     */
    fun react(messageId: String, emoji: String, remove: Boolean)

    /**
     * Takes one of this account's own messages back, for everyone it was sent to.
     *
     * The other half of the withdrawal this app has always been able to receive. Only an
     * outgoing message, and only inside [WITHDRAW_WINDOW_MS] -- see [canWithdraw], which is
     * the same rule the menu is built from, so nothing is offered that would then be refused.
     */
    fun withdraw(messageId: String)

    companion object {
        /**
         * How long a sender has to take a message back.
         *
         * Signal's `normalDeleteMaxAgeInSeconds`, a day, from `RemoteConfig`. The receive
         * side allows a day more for delivery; the send side does not, because a withdrawal
         * sent later than this is one the recipient will refuse and nobody would be told.
         */
        const val WITHDRAW_WINDOW_MS = 24L * 60 * 60 * 1000

        /**
         * Whether this message can still be taken back, which is Signal's own
         * `MessageConstraintsUtil.isValidRemoteDeleteSend` reduced to what this app has:
         * it has to be ours, and it has to be inside the window.
         */
        fun canWithdraw(outgoing: Boolean, sentAt: Long, now: Long = System.currentTimeMillis()) =
            outgoing && now - sentAt < WITHDRAW_WINDOW_MS

        /**
         * Whether one of this account's messages can still be edited.
         *
         * Signal's `isValidEditMessageSend`: whatever may be taken back, less what an edit
         * cannot carry -- view-once, a voice note, a sticker, a contact card. This app edits text
         * only, so a message with an attachment is left alone rather than sent without it; and
         * one that never went has nobody to receive a new version of it.
         */
        fun canEdit(
            outgoing: Boolean,
            sentAt: Long,
            viewOnce: Boolean,
            hasAttachments: Boolean,
            sendState: Int,
            now: Long = System.currentTimeMillis()
        ) = canWithdraw(outgoing, sentAt, now) && !viewOnce && !hasAttachments &&
            sendState == com.wanderwildwood.kotozute.model.SignalMessage.SEND_SENT
    }

    /**
     * Block or unblock this thread's other party on the Signal account itself. Throws if
     * Signal cannot be reached, so the caller can say so rather than imply success.
     */
    fun setBlocked(threadKey: String, blocked: Boolean)

    fun setPinned(threadKey: String, pinned: Boolean)

    /** Mute or unmute here, or, while only chosen chats notify, choose it or not. */
    fun setMuted(threadKey: String, muted: Boolean)

    /**
     * Delete messages whose disappearing deadline has passed. Returns how many went. Reads
     * already hide them; this is what stops the phone being the copy that outlives the timer.
     */
    fun purgeExpired(): Int

    /**
     * Deletes attachment files that no message refers to any more, returning how many went.
     *
     * The backstop behind deleting a message's files by name. Runs rarely: it walks every
     * message row, and an orphan costs only disk until the next pass.
     */
    fun purgeAbandonedAttachments(): Int

    /**
     * Encrypts Signal attachments, and the one key, that older versions stored on the phone
     * in the clear. Background work; safe to stop and to run again.
     *
     * @return how many attachments are still waiting.
     */
    fun sealStorageAtRest(): Int

    /**
     * Whether Signal attachments are encrypted on this phone and cannot be opened, because
     * the phone's keystore will not give up their key. Nothing is deleted in that state, and
     * it can pass: a restart of the phone is the usual cure.
     */
    fun attachmentsLocked(): Boolean

    /**
     * How many encrypted Signal attachments can never be opened again, because the
     * keystore entry that sealed their key is gone rather than refusing for now. 0 when none.
     * Blocking.
     */
    fun unreadableAttachmentCount(): Int

    /**
     * Removes the attachments [unreadableAttachmentCount] counts, so new ones can be kept
     * under a new key. Messages are not touched. Does nothing while the key may only be
     * refusing for now. Blocking.
     *
     * @return true when nothing unreadable is left.
     */
    fun removeUnreadableAttachments(): Boolean

    /**
     * Removes unencrypted working copies of attachments from the cache: ones a stopped
     * playback left behind, and ones staged for another app some hours ago.
     *
     * @return how many files went.
     */
    fun cleanWorkingCopies(): Int

    /**
     * Tries again for attachments that did not arrive the first time, returning how many did.
     *
     * Three immediate attempts cover a dropped socket; they do not cover a phone with no usable
     * connection for the length of one batch. Bounded to a day, as upstream's download job is.
     */
    fun retryPendingAttachments(): Int

    /** Put a thread back to unread, so it is picked up again later. */
    fun markUnread(threadKey: String)

    /** Whether the thread holds anything from the other side -- what [markUnread] marks. */
    fun hasIncoming(threadKey: String): Boolean

    /** Whether this thread's notifications are silenced. Read on the notification path. */
    fun isMuted(threadKey: String): Boolean
    fun getMessages(threadKey: String): RealmResults<SignalMessage>

    fun connectionState(): Observable<ConnectionState>

    /** How setting a conversation's disappearing-messages timer went. */
    enum class TimerSet { SET, NOT_ALLOWED, NOT_A_MEMBER, ENDED, FAILED }

    /** Sets how long messages in [threadKey] last, 0 for ever. Blocks; not the main thread. */
    fun setDisappearingTimer(threadKey: String, seconds: Int): TimerSet

    /** Names of whoever is typing in [threadKey] now, and again whenever that changes. */
    fun typing(threadKey: String): Observable<List<String>>

    /** The reader changed the draft in [threadKey]. Main thread. Sends "typing" as Signal does. */
    fun composing(threadKey: String)

    /** The reader stopped writing in [threadKey]: cleared the draft, left, or [sent] it. */
    fun stoppedComposing(threadKey: String, sent: Boolean = false)

    /** Signal voice calls on this phone. */
    fun calls(): SignalCallControl

    /**
     * Emits each newly stored *incoming* message, once. Notifications live in the
     * presentation layer, so the repository announces rather than notifies -- and because
     * it emits only on a genuinely new row, a message replayed on reconnect cannot ring
     * twice.
     */
    fun newIncoming(): Observable<SignalMessage>

    /**
     * Thread keys whose messages have just been removed -- withdrawn by their sender, expired,
     * or deleted on another device.
     *
     * The notification carries the message text. Removing the row leaves that text on the lock
     * screen until the conversation is next opened, so a withdrawal -- the one gesture whose
     * entire purpose is to unsay something -- left it legible exactly where it is most read.
     */
    fun messagesRemoved(): Observable<String>

    /**
     * Thread keys where one of our own messages has just changed how it stands: filed as
     * sending, sent, not sent, delivered, read or opened. Emitted after the write has committed.
     *
     * The open conversation redraws the row from this rather than waiting for the database's
     * own change notice: that notice reached the screen anywhere from at once to forty seconds
     * after a send had settled, and until it came the row went on saying "Sending…".
     */
    fun sendStatesChanged(): Observable<String>

    /**
     * Emitted when names may have been learned: after a received batch, a profile fetch or a
     * contacts sync has been written. An open group reads its senders' names again on this;
     * nothing else says so, since those names are not in the database the screen watches.
     */
    fun namesChanged(): Observable<Unit>

    /**
     * Thread keys the account has finished reading: somewhere else, or here by any route other
     * than opening the conversation (mark all read, a selection, Desktop Sync).
     *
     * A linked device is one of several, and the person reading on another one has already
     * seen the message. Marking it read here was only half of it: the notification stayed on
     * the lock screen, announcing something already dealt with, and the only way to clear it
     * was to open a conversation with nothing new in it. Signal dismisses on a read sync for
     * exactly this reason.
     */
    fun conversationsRead(): Observable<String>
}

/** One thread that matched a search, and what matched in it. */
data class SignalSearchHit(val thread: SignalThread, val messages: Int, val snippet: String)

/** One device on the Signal account. Id 1 is the primary; the rest are linked. */
/** This account's username, and who sees its number and can find it by it. */
data class SignalPrivacy(val username: String?, val everybodySeesNumber: Boolean, val findableByNumber: Boolean)

data class SignalDevice(val id: Int, val name: String, val created: Long, val lastSeen: Long = 0L) {
    val isPrimary: Boolean get() = id == 1
}

/** The Signal account this phone is a device on. */
data class SignalAccount(
    val number: String,
    val selfUuid: String,
    val devices: List<SignalDevice>,
    /** Which of [devices] this phone is, or 0 when it could not be worked out. */
    val thisDeviceId: Int = 0
)

/** A contact's safety number, and whether their key is still the one that was accepted. */
data class SignalIdentity(val safetyNumber: String, val trustLevel: String) {
    val changed: Boolean get() = trustLevel == "UNTRUSTED"
    val verified: Boolean get() = trustLevel == "TRUSTED_VERIFIED"
}

/** How adding another device to this account ended. */
enum class AddDeviceResult { Linked, BadCode, LimitReached, NotPrimary, Failed }
