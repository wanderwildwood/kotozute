/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.feature.compose

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.Vibrator
import android.telephony.SmsMessage
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import androidx.core.net.toFile
import com.google.android.exoplayer2.util.MimeTypes
import com.wanderwildwood.kotozute.common.QkMediaPlayer
import com.wanderwildwood.kotozute.contentproviders.MmsPartProvider
import com.wanderwildwood.kotozute.manager.BluetoothMicManager
import com.wanderwildwood.kotozute.manager.MediaRecorderManager
import com.wanderwildwood.kotozute.manager.MediaRecorderManager.AUDIO_FILE_PREFIX
import com.wanderwildwood.kotozute.manager.MediaRecorderManager.AUDIO_FILE_SUFFIX
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDisposable
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.Navigator
import com.wanderwildwood.kotozute.common.base.QkViewModel
import com.wanderwildwood.kotozute.common.util.ClipboardUtils
import com.wanderwildwood.kotozute.common.util.MessageDetailsFormatter
import com.wanderwildwood.kotozute.common.util.PeopleOrder
import com.wanderwildwood.kotozute.common.util.extensions.makeToast
import com.wanderwildwood.kotozute.common.widget.QkContextMenuRecyclerView
import com.wanderwildwood.kotozute.compat.SubscriptionManagerCompat
import com.wanderwildwood.kotozute.extensions.asObservable
import com.wanderwildwood.kotozute.extensions.isImage
import com.wanderwildwood.kotozute.extensions.isSmil
import com.wanderwildwood.kotozute.extensions.isText
import com.wanderwildwood.kotozute.extensions.isVideo
import com.wanderwildwood.kotozute.extensions.mapNotNull
import com.wanderwildwood.kotozute.interactor.ActionDelayedMessage
import com.wanderwildwood.kotozute.interactor.AddScheduledMessage
import com.wanderwildwood.kotozute.interactor.DeleteMessages
import com.wanderwildwood.kotozute.interactor.MarkRead
import com.wanderwildwood.kotozute.interactor.SendExistingMessage
import com.wanderwildwood.kotozute.interactor.SendNewMessage
import com.wanderwildwood.kotozute.manager.ActiveConversationManager
import com.wanderwildwood.kotozute.manager.PermissionManager
import com.wanderwildwood.kotozute.model.Attachment
import com.wanderwildwood.kotozute.model.Conversation
import com.wanderwildwood.kotozute.model.Message
import com.wanderwildwood.kotozute.model.MmsPart
import com.wanderwildwood.kotozute.model.Recipient
import com.wanderwildwood.kotozute.model.getText
import com.wanderwildwood.kotozute.repository.ContactRepository
import com.wanderwildwood.kotozute.repository.ConversationRepository
import com.wanderwildwood.kotozute.repository.MessageRepository
import com.wanderwildwood.kotozute.repository.ScheduledMessageRepository
import com.wanderwildwood.kotozute.util.ActiveSubscriptionObservable
import com.wanderwildwood.kotozute.util.FileUtils
import com.wanderwildwood.kotozute.util.PhoneNumberUtils
import com.wanderwildwood.kotozute.util.Preferences
import com.wanderwildwood.kotozute.util.Signature
import com.wanderwildwood.kotozute.extensions.getResourceBytes
import com.wanderwildwood.kotozute.util.Constants.Companion.DELAY_CANCELLED_CACHED_ATTACHMENTS_FILE_PREFIX
import com.wanderwildwood.kotozute.util.Constants.Companion.SAVED_MESSAGE_TEXT_FILE_PREFIX
import com.wanderwildwood.kotozute.util.tryOrNull
import io.reactivex.Observable
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.rxkotlin.Observables
import io.reactivex.rxkotlin.plusAssign
import io.reactivex.rxkotlin.withLatestFrom
import io.reactivex.schedulers.Schedulers
import io.reactivex.subjects.BehaviorSubject
import io.reactivex.subjects.PublishSubject
import io.reactivex.subjects.Subject
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Named

class ComposeViewModel @Inject constructor(
    @Named("query") private val query: String,
    @Named("threadId") private val threadId: Long,
    @Named("addresses") private val addresses: List<String>,
    @Named("text") private val sharedText: String,
    @Named("attachments") val sharedAttachments: List<Attachment>,
    @Named("mode") private val mode: String,
    @Named("subscriptionId") val sharedSubscriptionId: Int,
    @Named("sendAsGroup") val sharedSendAsGroup: Boolean?,
    @Named("scheduleDateTime") val sharedScheduledDateTime: Long,
    @Named("replacesScheduledId") replacesScheduledId: Long,
    private val contactRepo: ContactRepository,
    private val context: Context,
    private val activeConversationManager: ActiveConversationManager,
    private val addScheduledMessage: AddScheduledMessage,
    private val actionDelayedMessage: ActionDelayedMessage,
    private val conversationRepo: ConversationRepository,
    private val signalRepo: com.wanderwildwood.kotozute.repository.SignalRepository,
    private val deleteMessages: DeleteMessages,
    private val markRead: MarkRead,
    private val markArchived: com.wanderwildwood.kotozute.interactor.MarkArchived,
    private val markUnarchived: com.wanderwildwood.kotozute.interactor.MarkUnarchived,
    private val markPinned: com.wanderwildwood.kotozute.interactor.MarkPinned,
    private val markUnpinned: com.wanderwildwood.kotozute.interactor.MarkUnpinned,
    private val markUnread: com.wanderwildwood.kotozute.interactor.MarkUnread,
    private val messageDetailsFormatter: MessageDetailsFormatter,
    private val messageRepo: MessageRepository,
    private val scheduledMessageRepo: ScheduledMessageRepository,
    private val navigator: Navigator,
    private val permissionManager: PermissionManager,
    private val phoneNumberUtils: PhoneNumberUtils,
    private val prefs: Preferences,
    private val sendExistingMessage: SendExistingMessage,
    private val sendNewMessage: SendNewMessage,
    private val subscriptionManager: SubscriptionManagerCompat,
    private val syncContacts: com.wanderwildwood.kotozute.interactor.SyncContacts,
    private val updateScheduledMessageAlarms: com.wanderwildwood.kotozute.interactor.UpdateScheduledMessageAlarms,
) : QkViewModel<ComposeView, ComposeState>(ComposeState(
        editingMode = threadId == 0L && addresses.isEmpty(),
        threadId = threadId,
        query = query)
) {
    private val chipsReducer: Subject<(List<Recipient>) -> List<Recipient>> = PublishSubject.create()

    /** Whether "Add to contacts" was pressed and the contacts app has not been come back from. */
    private var addedContact = false
    private val conversation: Subject<Conversation> = BehaviorSubject.create()
    private val messages: Subject<List<Message>> = BehaviorSubject.create()
    private val selectedChips: Subject<List<Recipient>> = BehaviorSubject.createDefault(listOf())
    private val searchResults: Subject<List<Message>> = BehaviorSubject.create()
    private val searchSelection: Subject<Long> = BehaviorSubject.createDefault(-1)

    private var shouldShowContacts = threadId == 0L && addresses.isEmpty()
    private var showScheduledToast = false

    /**
     * The scheduled message this screen is editing, or -1. It stays on the schedule until the
     * edited copy has been rescheduled or sent, and only then is it taken off.
     */
    @Volatile private var replacingScheduledId = replacesScheduledId

    private var bluetoothMicManager: BluetoothMicManager? = null

    init {
        // Held back from sending while it is being edited here. See [ScheduledEdits].
        com.wanderwildwood.kotozute.interactor.ScheduledEdits.begin(replacesScheduledId)

        // set shared subscription into state if set
        subscriptionManager.activeSubscriptionInfoList.firstOrNull {
            it.subscriptionId == sharedSubscriptionId
        }?.let { newState { copy(subscription = it)} }

        // set shared scheduled datetime into state if set
        if (sharedScheduledDateTime != 0L)
            newState { copy (scheduled = sharedScheduledDateTime) }

        // set shared sendAsGroup into state if set
        if (sharedSendAsGroup != null)
            newState { copy(sendAsGroup = sharedSendAsGroup) }

        // set shared attachments into state
        newState { copy(attachments = sharedAttachments) }

        // set initial conversation title synchronously to prevent title flash
        threadId.takeIf { it != 0L }
            ?.let(conversationRepo::getConversation)
            ?.let { conversation -> newState { copy(conversationtitle = conversation.getTitle()) } }

        val initialConversation = threadId.takeIf { it != 0L }
            ?.let(conversationRepo::getConversationAsync)
            ?.asObservable()
            ?: Observable.empty()

        val selectedConversation = selectedChips
            .filter { recipients -> recipients.isNotEmpty() }
            .map { recipients -> recipients.map { it.address } }
            .distinctUntilChanged()
            .doOnNext { newState { copy(loading = true) } }
            .observeOn(Schedulers.io())  // background thread for possible long telephony running
            .doOnNext { addresses ->
                // null when the provider won't give us a thread id, which is what happens
                // without READ_SMS -- a permission the default-SMS role grants and nothing
                // else does. Nothing downstream will ever emit for a conversation that was
                // never created, so stop the spinner here rather than leave the screen
                // reading "Loading" for as long as it is open.
                // A chat made here starts as Settings > Group messages says; one found keeps
                // its own choice.
                if (conversationRepo.getOrCreateConversation(addresses, prefs.sendAsGroup.get()) == null) {
                    newState { copy(loading = false) }
                }
            }
            .observeOn(AndroidSchedulers.mainThread())
            .switchMap { addresses ->
                // monitors convos and triggers when wanted convo is present
                conversationRepo.getConversations(false)
                    .asObservable()
                    // isValid as well as isLoaded: a Realm results handle can be loaded
                    // but already invalidated, and reading it then throws.
                    .filter { conversations -> conversations.isLoaded && conversations.isValid }
                    .mapNotNull { conversationRepo.getConversation(addresses) }
                    .doOnNext { newState { copy(loading = false) } }
            }
            .doOnError { e ->
                // Without this the stream dies silently and compose is stuck on a
                // spinner forever. (Ported from QUIK 5687ec1f.)
                Timber.e(e, "Error while resolving conversation")
                newState { copy(loading = false) }
            }

        // Merges two potential conversation sources (constructor threadId and contact selection)
        // into a single stream of conversations. If the conversation was deleted, notify the
        // activity to shut down
        disposables += selectedConversation
            .mergeWith(initialConversation)
            .filter { it.isLoaded }
            .filter { conversation ->
                conversation.isValid.also { if (!it) newState { copy(hasError = true) } }
            }
            // The doOnError above logs and stops the spinner, but a stream that ends in
            // error still needs somewhere to put the error: without this arm it reached
            // RxJava's default handler as OnErrorNotImplementedException and killed the
            // app. Nothing here is worth a crash -- the screen has a title and a keyboard
            // whether or not the conversation resolved.
            .subscribe(conversation::onNext) { e ->
                Timber.e(e, "Error while opening the conversation")
                newState { copy(loading = false) }
            }

        if (addresses.isNotEmpty())
            selectedChips.onNext(addresses.map { address -> Recipient(address = address) })

        disposables += syncContacts
        disposables += chipsReducer
                .scan(listOf<Recipient>()) { previousState, reducer -> reducer(previousState) }
                .doOnNext { chips -> newState { copy(selectedChips = chips) } }
                .skipUntil(state.filter { state -> state.editingMode })
                .takeUntil(state.filter { state -> !state.editingMode })
                .subscribe(selectedChips::onNext)

        // update state sendAsGroup when conversation sendAsGroup value changes
        disposables += conversation
            .map { conversation -> conversation.sendAsGroup }
            .distinctUntilChanged()
            .doOnNext { sendAsGroup -> newState { copy(sendAsGroup = sendAsGroup) } }
            .subscribe()

        // Offer a way across to Signal when the same person is on both rails. Only for a
        // one-to-one thread: a Signal group and an MMS group are different groups with
        // different membership, not two views of one conversation.
        disposables += conversation
            .distinctUntilChanged()
            // The address is read HERE, before the hop to io. These are managed Realm
            // objects and they belong to the thread that made them; touching one from an
            // Rx worker throws "Realm access from incorrect thread" and takes the app down.
            // Only the String crosses, so the lookup below never touches Realm at all.
            .map { conversation ->
                // Both read here, before the hop to io: these are managed Realm objects
                // and they belong to the thread that made them.
                conversation.id to conversation.recipients
                    .takeIf { it.size == 1 }
                    ?.firstOrNull()
                    ?.address
                    .orEmpty()
            }
            .observeOn(Schedulers.io())
            .doOnNext { (conversationId, address) ->
                // A link made by hand first. It is how the rails are joined for a contact
                // whose Signal shares no number, and one set from the browser has to hold
                // here too, or the pair is joined in one place and separate in the other.
                // Looking the number up where Signal does not know it yet: a contact added
                // since the last lookup starts on texts, and this is how the badge across to
                // Signal appears for them as it does for an established pair.
                val key = signalRepo.linkedThreadKeyFor(conversationId)
                    ?: address.takeIf { it.isNotBlank() }
                        ?.let { runCatching { signalRepo.signalThreadKeyLookingUp(it) }.getOrNull() }
                newState { copy(signalThreadKey = key) }
            }
            .subscribe()

        // The same crossing while composing a new conversation, which is the only way there
        // is to start one on Signal: pick a person, and if Signal knows them the badge
        // appears and takes you to their Signal thread. The thread already exists -- Signal's
        // directory gives one per contact -- it simply has no messages in it yet.
        disposables += selectedChips
            // Same rule as above, and this is the one that actually bit: choosing a contact
            // in the composer crashed the app outright, because the chip's Recipient was
            // read on an io worker. The address comes off the chip on the thread that
            // emitted it; only the String goes on to the lookup.
            .map { chips ->
                chips.takeIf { it.size == 1 }
                    ?.firstOrNull()
                    ?.address
                    .orEmpty()
            }
            .observeOn(Schedulers.io())
            .map { address ->
                address.takeIf { it.isNotBlank() }
                    ?.let { runCatching { signalRepo.signalThreadKeyLookingUp(it) }.getOrNull() }
                    .orEmpty()
            }
            .distinctUntilChanged()
            .doOnNext { key -> newState { copy(composeSignalThreadKey = key.ifEmpty { null }) } }
            .subscribe()

        // update recipient count whenever conversation changes
        disposables += conversation
            .distinctUntilChanged()
            // Counted before the hop, for the reason above. Inherited from upstream with
            // the read on the wrong side; it survived because a count of a RealmList often
            // answers from cache, which makes it a crash that waits for the wrong moment
            // rather than one that isn't there.
            .map { conversation -> conversation.recipients.size }
            .observeOn(Schedulers.io())
            .doOnNext { count -> newState { copy(recipientCount = count) } }
            .subscribe()

        // When the conversation changes, mark read, and update the recipientId and the messages for the adapter
        disposables += conversation
                .distinctUntilChanged { conversation -> conversation.id }
                .observeOn(AndroidSchedulers.mainThread())
                .map { conversation ->
                    val messages = messageRepo.getMessages(conversation.id)
                    newState { copy(threadId = conversation.id, messages = Pair(conversation, messages)) }
                    messages
                }
                .switchMap { messages -> messages.asObservable() }
                .subscribe(messages::onNext)

        disposables += conversation
                .map { conversation -> conversation.getTitle() }
                .distinctUntilChanged()
                .subscribe { title -> newState { copy(conversationtitle = title) } }

        // Whether "Add to contacts" has anything to offer: one recipient, not already known.
        // `contact == null` is the same test the inbox's own long-press menu uses, so the two
        // doors agree about when the action exists.
        disposables += conversation
                .map { conversation ->
                    conversation.recipients.size == 1 &&
                        conversation.recipients.first()?.contact == null
                }
                .distinctUntilChanged()
                .subscribe { can -> newState { copy(canAddContact = can) } }

        // Which of Mute and Unmute the menu offers. Read from the preference rather than
        // held only in the state, so a change made on the conversation's own notification
        // screen is reflected here when the thread comes back to the front.
        disposables += conversation
                .map { conversation -> conversation.id }
                .distinctUntilChanged()
                .subscribe { id -> newState { copy(muted = !prefs.notifications(id).get()) } }

        // Which of Pin and Unpin, Archive and Unarchive the menu offers.
        disposables += conversation
                .map { conversation -> conversation.pinned to conversation.archived }
                .distinctUntilChanged()
                .subscribe { (pinned, archived) -> newState { copy(pinned = pinned, archived = archived) } }

        disposables += conversation
                .map { conversation -> conversation.id }
                .distinctUntilChanged()
                .withLatestFrom(state) { id, state -> messageRepo.getMessages(id, state.query) }
                .switchMap { messages -> messages.asObservable() }
                .takeUntil(state.map { it.query }.filter { it.isEmpty() })
                .filter { messages -> messages.isLoaded }
                .filter { messages -> messages.isValid }
                .subscribe(searchResults::onNext)

        // on conversation change/init, work out how many non-me participants of the conversation
        // have a valid address (subscriber number) for replying/sending to
        disposables += conversation
            .distinctUntilChanged { conversation -> conversation.id }
            .observeOn(AndroidSchedulers.mainThread())
            .map { conversation ->
                var possibleNumbers = 0
                conversation.recipients.forEach { recipient ->
                    if (phoneNumberUtils.isPossibleNumber(recipient.address))
                        ++possibleNumbers
                }
                possibleNumbers
            }
            .subscribe { validRecipientNumbers ->
                newState { copy(validRecipientNumbers = validRecipientNumbers) }
            }

        disposables += Observables.combineLatest(searchSelection, searchResults) { selected, messages ->
            if (selected == -1L) {
                messages.lastOrNull()?.let { message -> searchSelection.onNext(message.id) }
            } else {
                val position = messages.indexOfFirst { it.id == selected } + 1
                newState { copy(searchSelectionPosition = position, searchResults = messages.size) }
            }
        }.subscribe()

        // The SIM a reply goes out on: the one the other person last wrote to, so an answer
        // comes from the number they know. Not the one last sent from: a message sent from the
        // wrong SIM by mistake would otherwise set every reply after it on the same wrong SIM.
        val latestSubId = messages
                .map { messages -> messages.lastOrNull { !it.isMe() }?.subId ?: -1 }
                .distinctUntilChanged()

        val subscriptions = ActiveSubscriptionObservable(subscriptionManager)
        disposables += Observables.combineLatest(latestSubId, subscriptions) { subId, subs ->
            // With nothing to go by, the SIM chosen for texts in Android's settings, and only
            // failing that the first slot. It was always the first slot, whatever the settings
            // said, so a phone with its eSIM set for texts sent from the physical SIM.
            val sub = if (subs.size > 1) {
                subs.firstOrNull { it.subscriptionId == subId }
                    ?: subs.firstOrNull { it.subscriptionId == subscriptionManager.defaultSmsSubscriptionId }
                    ?: subs[0]
            } else null
            newState { copy(subscription = sub) }
        }.subscribe()

        // checks if there are any scheduled messages in convo
        disposables += conversation
            .distinctUntilChanged { conversation -> conversation.id }
            .observeOn(AndroidSchedulers.mainThread())
            .switchMap { conversation ->
                scheduledMessageRepo
                    .getScheduledMessagesForConversation(conversation.id)
                    .asFlowable()
                    .toObservable()
            }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe { liveResults ->
                val hasAny = liveResults.isNotEmpty()
                newState { copy(hasScheduledMessages = hasAny) }
            }

        // actions
        if (mode == "scheduling")
            newState { copy(scheduling = true) }
    }

    @SuppressLint("StringFormatInvalid")
    override fun bindView(view: ComposeView) {
        super.bindView(view)

        val sharing = (sharedText.isNotEmpty() || sharedAttachments.isNotEmpty())
        if (shouldShowContacts) {
            shouldShowContacts = false
            view.showContacts(sharing, selectedChips.blockingFirst())
        }

        view.chipsSelectedIntent
                .withLatestFrom(selectedChips) { hashmap, chips ->
                    // If there's no contacts already selected, and the user cancelled the contact
                    // selection, close the activity
                    if (hashmap.isEmpty() && chips.isEmpty()) {
                        newState { copy(hasError = true) }
                    }
                    // Filter out any numbers that are already selected
                    hashmap.filter { (address) ->
                        chips.none { recipient -> phoneNumberUtils.compare(address, recipient.address) }
                    }
                }
                .filter { hashmap -> hashmap.isNotEmpty() }
                .map { hashmap ->
                    hashmap.map { (address, lookupKey) ->
                        conversationRepo.getRecipients()
                                .asSequence()
                                .filter { recipient -> recipient.contact?.lookupKey == lookupKey }
                                .firstOrNull { recipient -> phoneNumberUtils.compare(recipient.address, address) }
                                ?: Recipient(
                                        address = address,
                                        contact = lookupKey?.let(contactRepo::getUnmanagedContact))
                    }
                }
                // A whole group comes in at once, and in no order of its own
                .map { people ->
                    PeopleOrder.sorted(people, { it.contact?.name }, { phoneNumberUtils.displayNumber(it.address) })
                }
                .autoDisposable(view.scope())
                .subscribe { chips ->
                    chipsReducer.onNext { list -> list + chips }
                    view.showKeyboard()
                }

        // Set the contact suggestions list to visible when the add button is pressed
        view.optionsItemIntent
                .filter { it == R.id.add }
                .withLatestFrom(selectedChips) { _, chips ->
                    newState { copy(saveDraft = false) }  // do not save draft on next activity invisibility
                    view.showContacts(sharing, chips)
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Update the list of selected contacts when a new contact is selected or an existing one is deselected
        view.chipDeletedIntent
                .autoDisposable(view.scope())
                .subscribe { contact ->
                    chipsReducer.onNext { contacts ->
                        val result = contacts.filterNot { it == contact }
                        if (result.isEmpty()) {
                            view.showContacts(sharing, result)
                        }
                        result
                    }
                }

        // When the menu is loaded, trigger a new state so that the menu options can be rendered correctly
        view.menuReadyIntent
                .autoDisposable(view.scope())
                .subscribe { newState { copy() } }

        // Show scheduled messages
        view.optionsItemIntent
            .filter {it == R.id.viewScheduledMessages}
            .withLatestFrom(state, conversation)
            .autoDisposable(view.scope())
            .subscribe { (_, _, conversation) ->
                navigator.showScheduled(conversation.id)
            }

        // toggle select all / select none
        view.optionsItemIntent
            .filter { it == R.id.select_all }
            .autoDisposable(view.scope())
            .subscribe { view.toggleSelectAll() }

        // Open the phone dialer if the call button is clicked
        view.optionsItemIntent
            .filter { it == R.id.addContact }
            .withLatestFrom(conversation) { _, conversation -> conversation }
            .mapNotNull { conversation -> conversation.recipients.firstOrNull()?.address }
            .autoDisposable(view.scope())
            .subscribe {
                addedContact = true
                navigator.addContact(it)
            }

        // Back from adding them: read the contacts again, once, so the name shows here at once.
        // The list screen does this on every change, but only while it is alive, and a
        // conversation opened straight from a notification has no list behind it.
        view.activityVisibleIntent
            .filter { visible -> visible && addedContact }
            .autoDisposable(view.scope())
            .subscribe {
                addedContact = false
                syncContacts.execute(Unit) {
                    // The screen holds a copy of the conversation that does not follow later
                    // writes, so its title would keep the number; fetch it afresh, now linked
                    // to the new contact, and hand that round instead.
                    val current = (conversation as? BehaviorSubject<Conversation>)?.value
                    current?.takeIf { it.isValid }
                        ?.let { conversationRepo.getConversation(it.id) }
                        ?.let(conversation::onNext)
                }
            }

        view.optionsItemIntent
            .filter { it == R.id.call }
            .withLatestFrom(state, conversation)
            .mapNotNull { (_, state, conversation) ->
                state.messages?.second?.lastOrNull { !it.isMe() }?.address // most recent non-me msg address
                    ?: conversation.recipients.firstOrNull()?.address  // first recipient in convo
            }
            .autoDisposable(view.scope())
            .subscribe { navigator.makePhoneCall(it) }

        // Mute, in the thread as well as in the list. It writes the same per-conversation
        // notification preference the settings screen writes, so the two can never
        // disagree about whether this conversation is quiet.
        view.optionsItemIntent
                .filter { it == R.id.mute || it == R.id.unmute }
                .withLatestFrom(conversation) { itemId, conversation ->
                    val notify = itemId == R.id.unmute
                    prefs.notifications(conversation.id).set(notify)
                    newState { copy(muted = !notify) }
                    // As SignalThreadActivity does: a note on muting, none on unmuting.
                    if (!notify) view.showMuted()
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Pin, Mark unread and Archive, as SignalThreadActivity's menu has them and doing what
        // it does with each: a pin stays on screen; marking unread leaves, since the
        // read-on-view would otherwise undo it at once; archiving leaves, as the row has gone.
        view.optionsItemIntent
                .filter { it == R.id.pinConversation || it == R.id.unpinConversation }
                .withLatestFrom(conversation) { itemId, conversation ->
                    val pin = itemId == R.id.pinConversation
                    if (pin) markPinned.execute(listOf(conversation.id))
                    else markUnpinned.execute(listOf(conversation.id))
                    newState { copy(pinned = pin) }
                }
                .autoDisposable(view.scope())
                .subscribe()

        view.optionsItemIntent
                .filter { it == R.id.markUnreadConversation }
                .withLatestFrom(conversation) { _, conversation -> conversation.id }
                .autoDisposable(view.scope())
                .subscribe { id ->
                    markUnread.execute(listOf(id))
                    view.leaveConversation()
                }

        // Both halves where this person also has a Signal thread, because the inbox shows one
        // row for both -- the rule SignalThreadActivity follows from the other side.
        // Archiving only the text half would leave the row where it was.
        view.optionsItemIntent
                .filter { it == R.id.archiveConversation || it == R.id.unarchiveConversation }
                .withLatestFrom(conversation, state) { itemId, conversation, state ->
                    val archive = itemId == R.id.archiveConversation
                    if (archive) markArchived.execute(listOf(conversation.id))
                    else markUnarchived.execute(listOf(conversation.id))
                    state.signalThreadKey?.let { key -> signalRepo.setArchived(key, archive) }
                    if (archive) context.makeToast(R.string.signal_archived_toast)
                    view.leaveConversation()
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Open the conversation settings if info button is clicked
        view.optionsItemIntent
                .filter { it == R.id.info }
                .withLatestFrom(conversation) { _, conversation -> conversation }
                .autoDisposable(view.scope())
                .subscribe { conversation -> navigator.showConversationInfo(conversation.id) }

        // Copy the message contents
        view.optionsItemIntent
                .filter { it == R.id.copy }
                .withLatestFrom(view.messagesSelectedIntent) { _, messageIds ->
                    ClipboardUtils.copy(
                        context,
                        messageIds
                            .mapNotNull(messageRepo::getMessage)
                            .sortedBy { it.date }
                            .getText()
                    )
                }
                .autoDisposable(view.scope())
                .subscribe { view.clearSelection() }

        // share the message text contents
        view.optionsItemIntent
            .filter { it == R.id.share }
            .observeOn(Schedulers.io())
            .withLatestFrom(view.messagesSelectedIntent) { _, messageIds -> messageIds }
            .mapNotNull { messageIds ->
                val filename = "$SAVED_MESSAGE_TEXT_FILE_PREFIX${
                    SimpleDateFormat(
                        "yyyy-MM-dd-HH-mm-ss",
                        Locale.getDefault()
                    ).format(System.currentTimeMillis())}.txt"

                val mimeType = "${MimeTypes.BASE_TYPE_TEXT}/plain"

                // save all messages text to a file in cache
                val (uri, e) = FileUtils.createAndWrite(
                        context,
                        FileUtils.Location.Cache,
                        filename,
                        mimeType,
                        messageIds
                            .mapNotNull(messageRepo::getMessage)
                            .sortedBy { it.date }
                            .getText()
                            .toByteArray()
                    )

                if (e is Exception)
                    Pair(filename, e)
                else {
                    // share file from cache
                    navigator.viewFile(
                        FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.messagesText",
                            uri.toFile()
                        ),
                        mimeType
                    )

                    Pair(filename, null)
                }
            }
            .observeOn(AndroidSchedulers.mainThread())
            .map { (filename, e) ->
                if (e is Exception)
                    Toast.makeText(
                        context,
                        context.getString(R.string.messages_text_share_file_error),
                        Toast.LENGTH_LONG
                    ).show().also {
                        Timber.e("Error writing to messages text cache file", e)
                    }
                else
                    Timber.d("Created and shared messages text file: $filename")
            }
            .autoDisposable(view.scope())
            .subscribe { view.clearSelection() }

        // Show the message details
        view.optionsItemIntent
                .filter { it == R.id.details }
                .withLatestFrom(view.messagesSelectedIntent) { _, messages -> messages }
                .mapNotNull { messages -> messages.firstOrNull().also { view.clearSelection() } }
                .mapNotNull(messageRepo::getMessage)
                .withLatestFrom(conversation) { message, conversation ->
                    val people = if (conversation.isValid) conversation.recipients else emptyList()
                    messageDetailsFormatter.format(message, people)
                }
                .autoDisposable(view.scope())
                .subscribe { view.showDetails(it) }

        // Show the delete message dialog if one or more messages selected
        view.optionsItemIntent
            .filter { it == R.id.delete }
            .withLatestFrom(view.messagesSelectedIntent) { _, selectedMessages -> selectedMessages }
            .filter { permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() } }
            .autoDisposable(view.scope())
            .subscribe { view.showDeleteDialog(it) }

        // show the clear current message dialog if no messages selected
        view.optionsItemIntent
            .filter { it == R.id.delete }
            .withLatestFrom(state) { _, state -> state }
            .filter { it.selectedMessages == 0 }
            .autoDisposable(view.scope())
            .subscribe { view.showClearCurrentMessageDialog() }

        // React to the one selected message. An SMS reaction is a text of its own ("Loved
        // “…”"), which the phone at the other end draws as a reaction.
        view.optionsItemIntent
            .filter { it == R.id.react }
            .withLatestFrom(view.messagesSelectedIntent) { _, messages -> messages }
            .filter { messages -> messages.isNotEmpty() }
            .observeOn(Schedulers.io())
            .map { messages -> messages.first().let { id -> id to messageRepo.myEmojiReaction(id) } }
            .observeOn(AndroidSchedulers.mainThread())
            .autoDisposable(view.scope())
            .subscribe { (id, mine) ->
                view.clearSelection()
                view.showReactionPicker(id, mine)
            }

        view.reactionPickedIntent
            .observeOn(Schedulers.io())
            .map { (id, emoji, remove) ->
                runCatching { messageRepo.sendEmojiReaction(id, emoji, remove) }
                    .onFailure { Timber.w(it, "sms: reaction") }
                    .getOrDefault(false)
            }
            .observeOn(AndroidSchedulers.mainThread())
            .autoDisposable(view.scope())
            .subscribe { sent -> if (!sent) view.showReactionFailed() }

        // Forward the message
        view.optionsItemIntent
            .filter { it == R.id.forward }
            .withLatestFrom(view.messagesSelectedIntent) { _, messages ->
                messages?.firstOrNull()?.let { messageRepo.getMessage(it) }?.let { message ->
                    navigator.showCompose(
                        message.getText(),
                        message.parts.filter { !it.isSmil() }.mapNotNull { it.getUri() }
                    )
                }
            }
            .autoDisposable(view.scope())
            .subscribe { view.clearSelection() }

        // expand message to show additional info
        view.optionsItemIntent
            .filter { it == R.id.show_status }
            .withLatestFrom(view.messagesSelectedIntent) { _, messages -> messages }
            .autoDisposable(view.scope())
            .subscribe { messageIds ->
                view.expandMessages(messageIds, true)
                view.clearSelection()
            }

        // Show the previous search result
        view.optionsItemIntent
                .filter { it == R.id.previous }
                .withLatestFrom(searchSelection, searchResults) { _, selection, messages ->
                    val currentPosition = messages.indexOfFirst { it.id == selection }
                    if (currentPosition <= 0L) messages.lastOrNull()?.id ?: -1
                    else messages.getOrNull(currentPosition - 1)?.id ?: -1
                }
                .filter { id -> id != -1L }
                .autoDisposable(view.scope())
                .subscribe(searchSelection)

        // Show the next search result
        view.optionsItemIntent
                .filter { it == R.id.next }
                .withLatestFrom(searchSelection, searchResults) { _, selection, messages ->
                    val currentPosition = messages.indexOfFirst { it.id == selection }
                    if (currentPosition >= messages.size - 1) messages.firstOrNull()?.id ?: -1
                    else messages.getOrNull(currentPosition + 1)?.id ?: -1
                }
                .filter { id -> id != -1L }
                .autoDisposable(view.scope())
                .subscribe(searchSelection)

        // Clear the search
        view.optionsItemIntent
                .filter { it == R.id.clear }
                .autoDisposable(view.scope())
                .subscribe { newState { copy(query = "", searchSelectionId = -1) } }

        // message part context menu item selected - save
        // Where the person picks (PartSaver), so no storage permission is asked for.
        view.contextItemIntent
            .filter { it.itemId == R.id.save }
            .autoDisposable(view.scope())
            .subscribe {
                val menuInfo = it.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                if (menuInfo.viewHolderValue != null) view.saveAttachment(menuInfo.viewHolderValue)
            }

        // message part context menu item selected - copy the picture
        view.contextItemIntent
            .filter { it.itemId == R.id.copyPicture }
            .autoDisposable(view.scope())
            .subscribe {
                val menuInfo = it.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                val part = menuInfo.viewHolderValue ?: return@subscribe
                val copied = ClipboardUtils.copyPicture(
                    context, MmsPartProvider().getUriForMmsPartId(context, part.id, part.getBestFilename())
                )
                context.makeToast(
                    if (copied) R.string.signal_message_copied else R.string.clipboard_unable_to_copy_to
                )
            }

        // message part context menu item selected - share
        view.contextItemIntent
            .filter { it.itemId == R.id.share }
            .autoDisposable(view.scope())
            .subscribe {
                val menuInfo = it.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                if (menuInfo.viewHolderValue != null)
                    navigator.shareFile(
                        MmsPartProvider().getUriForMmsPartId(
                            context, menuInfo.viewHolderValue.id,
                            menuInfo.viewHolderValue.getBestFilename()),
                        menuInfo.viewHolderValue.type
                    )
            }

        // message part context menu item selected - forward
        view.contextItemIntent
            .filter { it.itemId == R.id.forward }
            .autoDisposable(view.scope())
            .subscribe {
                val menuInfo = it.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                if (menuInfo.viewHolderValue != null)
                    navigator.showCompose("", listOf(menuInfo.viewHolderValue.getUri()))
            }

        // message part context menu item selected - react to the message the part is in
        view.contextItemIntent
            .filter { it.itemId == R.id.react }
            .mapNotNull { item ->
                val menuInfo = item.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                menuInfo.viewHolderValue?.messages?.firstOrNull()?.id
            }
            .observeOn(Schedulers.io())
            .map { id -> id to messageRepo.myEmojiReaction(id) }
            .observeOn(AndroidSchedulers.mainThread())
            .autoDisposable(view.scope())
            .subscribe { (id, mine) -> view.showReactionPicker(id, mine) }

        // message part context menu item selected - delete the message the part is in.
        // Same question and same default-app check as the toolbar's trash.
        view.contextItemIntent
            .filter { it.itemId == R.id.delete }
            .mapNotNull { item ->
                val menuInfo = item.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                menuInfo.viewHolderValue?.messages?.firstOrNull()?.id
            }
            .filter { permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() } }
            .autoDisposable(view.scope())
            .subscribe { id -> view.showDeleteDialog(listOf(id)) }

        // message part context menu item selected - open externally
        view.contextItemIntent
            .filter { it.itemId == R.id.openExternally }
            .autoDisposable(view.scope())
            .subscribe {
                val menuInfo = it.menuInfo as QkContextMenuRecyclerView.ContextMenuInfo<Long, MmsPart>
                if (menuInfo.viewHolderValue != null && com.wanderwildwood.kotozute.util.ContactCardFile.isVCardType(menuInfo.viewHolderValue.type))
                    navigator.viewContactCard(menuInfo.viewHolderValue.id)
                else if (menuInfo.viewHolderValue != null)
                    navigator.viewFile(
                        MmsPartProvider().getUriForMmsPartId(
                            context, menuInfo.viewHolderValue.id,
                            menuInfo.viewHolderValue.getBestFilename()),
                        menuInfo.viewHolderValue.type
                    )
            }

        // toggle the group sending mode and update the conversation saved value
        //
        // The screen's own state changes first (QUIK 701661598 / 7e44142b4): a chat being
        // made has no messages yet, and Realm tells nobody when an empty conversation
        // changes, so waiting for the saved value to come back left the switch where it was
        // -- and the send used the old choice.
        view.sendAsGroupIntent
            .withLatestFrom(state) { _, state -> !state.sendAsGroup }
            .doOnNext { group -> newState { copy(sendAsGroup = group) } }
            .observeOn(Schedulers.io())
            // The lambda's last expression returns Unit, and RxJava's combiner is declared
            // to return a non-null R -- which Kotlin 2 will no longer infer as Unit.
            .withLatestFrom(conversation) { group, conversation ->
                conversationRepo.updateSendAsGroup(conversation.id, group)
                Unit
            }
            .autoDisposable(view.scope())
            .subscribe()

        // Scroll to search position
        searchSelection
                .filter { id -> id != -1L }
                .doOnNext { id -> newState { copy(searchSelectionId = id) } }
                .autoDisposable(view.scope())
                .subscribe(view::scrollToMessage)

        // Theme changes
        prefs.keyChanges
                .filter { key -> key.contains("theme") }
                .doOnNext { view.themeChanged() }
                .autoDisposable(view.scope())
                .subscribe()

        // Media attachment clicks
        view.messagePartClickIntent
                .mapNotNull(messageRepo::getPart)
                .filter { part -> part.isImage() || part.isVideo() }
                .autoDisposable(view.scope())
                .subscribe { part -> navigator.showMedia(part.id) }

        // Non-media attachment clicks
        view.messagePartClickIntent
                .mapNotNull(messageRepo::getPart)
                .filter { part -> !part.isImage() && !part.isVideo() }
                .autoDisposable(view.scope())
                .subscribe {
                    if (com.wanderwildwood.kotozute.util.ContactCardFile.isVCardType(it.type)) navigator.viewContactCard(it.id)
                    else navigator.viewFile(
                        MmsPartProvider().getUriForMmsPartId(context, it.id, it.getBestFilename()),
                        it.type
                    )
                }

        // Update the State when the message selected count changes
        view.messagesSelectedIntent
                .map { selectedMessageIds ->
                    Pair(
                        selectedMessageIds.size,
                        selectedMessageIds.any {
                            messageRepo.getMessage(it)?.hasNonWhitespaceText() ?: false
                        }
                    )
                }
                .autoDisposable(view.scope())
                .subscribe {
                    newState {
                        copy(
                            selectedMessages = it.first,
                            selectedMessagesHaveText = it.second,
                            editingMode = false
                        )
                    }
                }

        // cancel sending a delayed message
        view.cancelDelayedIntent
            // most important thing first - cancel the send timer
            .map {
                messageId -> messageRepo.cancelDelayedSmsAlarm(messageId)

                messageRepo.getUnmanagedMessage(messageId).also {
                    // copy text from copy of message being cancelled
                    view.setDraft(it?.getText(false) ?: "")
                }
            }
            .observeOn(Schedulers.io())
            .map { unmanagedMessage ->
                // get attachments from copy of message and save locally to be attached to current
                // message. it's done this way because the original message is being deleted and
                // it's mms:// provider attachment uris will go away from
                // it's understood that images re-attached this way could be lower quality than the
                // originals because they may have been reduced to fit in the cancelled mms.
                // in, hopefully, rare cases they could become ridiculously low res if sent and
                // cancelled multiple times with other attachments that force them small.
                // but what can you do.
                unmanagedMessage.parts.filter { !(it.isSmil() || it.isText()) }
                    .mapNotNull { unmanagedMessagePart ->
                        try {
                            // get best name of attachment uri
                            val filename = unmanagedMessagePart.getBestFilename()

                            val (cacheFileUri, e) = FileUtils.createAndWrite(
                                context,
                                FileUtils.Location.Cache,
                                "$DELAY_CANCELLED_CACHED_ATTACHMENTS_FILE_PREFIX-" +
                                                    "${UUID.randomUUID()}/${filename}",
                                unmanagedMessagePart.type,
                                unmanagedMessagePart.getUri().getResourceBytes(context)
                            )
                            if (e is Exception)
                                throw e

                            Attachment(context, cacheFileUri)
                        } catch (e: Exception) {
                            null
                        }
                    }
                    .let {
                        listOfAttachments -> newState { copy(attachments = listOfAttachments) }
                    }

                unmanagedMessage.id
            }
            .autoDisposable(view.scope())
            .subscribe { messageId ->
                // cancel/delete the message
                actionDelayedMessage.execute(
                    ActionDelayedMessage.Params(messageId, ActionDelayedMessage.Action.Cancel)
                )
            }

        // send a delayed message now
        view.sendDelayedNowIntent
            .autoDisposable(view.scope())
            .subscribe { messageId ->
                actionDelayedMessage.execute(
                    ActionDelayedMessage.Params(messageId, ActionDelayedMessage.Action.Send)
                )
            }

        // resend a failed message
        view.resendIntent
            .mapNotNull(messageRepo::getMessage)
            .filter { message -> message.isFailedMessage() }
            .doOnNext { message -> sendExistingMessage.execute(message.id) }
            .autoDisposable(view.scope())
            .subscribe()

        // Show the message details
        view.messageLinkAskIntent
            .autoDisposable(view.scope())
            .subscribe { view.showMessageLinkAskDialog(it) }

        // Set the current conversation
        Observables
                .combineLatest(
                        view.activityVisibleIntent.distinctUntilChanged(),
                        conversation.mapNotNull { conversation ->
                            conversation.takeIf { it.isValid }?.id
                        }.distinctUntilChanged())
                { visible, threadId ->
                    when (visible) {
                        true -> {
                            activeConversationManager.setActiveConversation(threadId)
                            markRead.execute(listOf(threadId))
                        }

                        false -> activeConversationManager.setActiveConversation(null)
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Save draft when the activity goes into the background
        view.activityVisibleIntent
                .filter { visible -> !visible }
                .withLatestFrom(conversation) { _, conversation -> conversation }
                .mapNotNull { conversation -> conversation.takeIf { it.isValid }?.id }
                .observeOn(Schedulers.io())
                .withLatestFrom(view.textChangedIntent, state) { threadId, draftText, state ->
                    // Not while editing a scheduled message: that text is still on the
                    // schedule, and a draft of it too would be a second copy to send by hand.
                    if (state.saveDraft && replacingScheduledId < 0)
                        conversationRepo.saveDraft(
                            threadId,
                            if (draftText.isNotBlank()) draftText.toString()
                            else ""
                        )

                    newState { copy(saveDraft = true) }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Open the attachment options
        view.attachIntent
                .autoDisposable(view.scope())
                .subscribe { newState { copy(attaching = !attaching) } }

        // Attach a photo from camera
        view.cameraIntent
                .autoDisposable(view.scope())
                .subscribe {
                    newState { copy(attaching = false) }
                    view.requestCamera()
                }

        // pick a photo or video from image provider apps
        view.attachImageFileIntent
            .doOnNext { newState { copy(attaching = false) } }
            .autoDisposable(view.scope())
            .subscribe { view.requestGallery() }

        // pick any file from any provider apps
        view.attachAnyFileIntent
            .doOnNext { newState { copy(attaching = false) } }
            .autoDisposable(view.scope())
            .subscribe { view.requestFilePicker() }

        // Choose a time to schedule the message
        view.scheduleIntent
                .doOnNext { newState { copy(attaching = false) } }
                .autoDisposable(view.scope())
                .subscribe { view.requestDatePicker() }

        view.scheduleAction
            .take(1)
            .doOnNext{ newState { copy(scheduling = false) } }
            .autoDisposable(view.scope())
            .subscribe { view.requestDatePicker() }

        // an attachment was picked by the user
        Observable.merge(
            view.attachAnyFileSelectedIntent.map { uri -> Attachment(context, uri) },
            view.inputContentIntent.map { inputContent -> Attachment(context, inputContent = inputContent) }
        )
            .autoDisposable(view.scope())
            .subscribe {
                newState { copy(attachments = attachments + it, attaching = false) }
            }

        // Set the scheduled time
        view.scheduleSelectedIntent
                .filter { scheduled ->
                    (scheduled > System.currentTimeMillis()).also { future ->
                        if (!future) context.makeToast(R.string.compose_scheduled_future)
                    }
                }
                .autoDisposable(view.scope())
                .subscribe { scheduled -> newState { copy(scheduled = scheduled) } }

        // Attach a contact
        view.attachContactIntent
                .doOnNext { newState { copy(attaching = false) } }
                .autoDisposable(view.scope())
                .subscribe { view.requestContact() }

        // Contact was selected for attachment
        // The card is read and written to a file here, once, and that file is what is
        // attached: see ContactCardFile for why the contact itself is not. A contact that
        // gives no card is said so, and nothing is attached.
        view.contactSelectedIntent
                .observeOn(Schedulers.io())
                .map { uri ->
                    com.wanderwildwood.kotozute.util.ContactCardFile.make(context, uri)
                        ?.let { java.util.Optional.of(it) } ?: java.util.Optional.empty()
                }
                .observeOn(AndroidSchedulers.mainThread())
                .autoDisposable(view.scope())
                .subscribe(
                    { card ->
                        if (card.isPresent) {
                            val attachment = Attachment(context, uri = card.get().uri)
                            newState { copy(attachments = attachments + attachment) }
                        } else {
                            context.makeToast(R.string.compose_contact_error)
                        }
                    }
                ) { error ->
                    context.makeToast(R.string.compose_contact_error)
                    Timber.w(error)
                }

        // Detach an attachment
        view.attachmentDeletedIntent
                .autoDisposable(view.scope())
                .subscribe {
                    newState { copy(attachments = attachments - it) }

                    // if the attachment is backed by a local file, delete the file
                    it.removeCacheFile()
                }

        conversation
                .map { conversation -> conversation.draft }
                .distinctUntilChanged()
                .autoDisposable(view.scope())
                .subscribe { draft ->

                    // If text was shared into the conversation, it should take priority over the
                    // existing draft
                    //
                    // TODO: Show dialog warning user about overwriting draft
                    if (sharedText.isNotBlank()) {
                        view.setDraft(sharedText)
                    } else {
                        view.setDraft(draft)
                    }
                }

        // set canSend state depending on if there is text input or an attachment
        canSendChanges(
            view.textChangedIntent,
            state
                .distinctUntilChanged { state -> state.attachments }    // attachments changed
                .map { it.attachments.size }
        )
            .autoDisposable(view.scope())
            .subscribe { canSend -> newState { copy(canSend = canSend) } }

        // Show the remaining character counter when necessary
        view.textChangedIntent
                .observeOn(Schedulers.computation())
                // The signature is sent too, so it is counted too.
                .mapNotNull { draft ->
                    tryOrNull {
                        SmsMessage.calculateLength(
                            Signature.counted(draft.toString(), prefs.activeSignature()),
                            prefs.unicode.get()
                        )
                    }
                }
                .map { array ->
                    val messages = array[0]
                    val remaining = array[2]
                    // ⚠ The limit is not a constant. calculateLength reports which encoding
                    // the draft has forced, and a message that has gone to sixteen bits holds
                    // 70 characters to a part rather than 160 -- so the same sentence that fit
                    // in one message yesterday is three today because a keyboard turned an
                    // apostrophe into a curly one. This is what people mean when a message to
                    // another country arrives in pieces or not at all.
                    val wide = array[3] == SmsMessage.ENCODING_16BIT

                    val counter = when {
                        // Ten characters out is fine warning when a part is 160. It is no
                        // warning at all when a part is 70 and nothing said the part got
                        // smaller, so on a re-encoded draft the count speaks from the start.
                        wide && messages <= 1 -> "$remaining"
                        messages <= 1 && remaining > 10 -> ""
                        messages <= 1 && remaining <= 10 -> "$remaining"
                        else -> "$remaining / $messages"
                    }
                    counter to wide
                }
                .distinctUntilChanged()
                .autoDisposable(view.scope())
                .subscribe { (remaining, wide) ->
                    newState { copy(remaining = remaining, wideCharacters = wide) }
                }

        // Cancel the scheduled time
        view.scheduleCancelIntent
                .autoDisposable(view.scope())
                .subscribe { newState { copy(scheduled = 0) } }

        // Toggle to the next sim slot
        view.changeSimIntent
                .withLatestFrom(state) { _, state ->
                    val subs = subscriptionManager.activeSubscriptionInfoList
                    val subIndex = subs.indexOfFirst { it.subscriptionId == state.subscription?.subscriptionId }
                    val subscription = when {
                        subIndex == -1 -> null
                        subIndex < subs.size - 1 -> subs[subIndex + 1]
                        else -> subs[0]
                    }

                    if (subscription != null) {
                        context.getSystemService<Vibrator>()?.vibrate(40)
                        context.makeToast(context.getString(R.string.compose_sim_changed_toast,
                                subscription.simSlotIndex + 1, subscription.displayName))
                    }

                    newState { copy(subscription = subscription) }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // shade clicked
        view.shadeIntent
            .autoDisposable(view.scope())
            .subscribe { newState { copy(attaching = false) } }

        // starting or stopping (change state) of audio message ui
        state
            .distinctUntilChanged { state -> state.audioMsgRecording }
            .skip(1)    // skip initial value
            .autoDisposable(view.scope())
            .subscribe {
                // stop any audio playback (ie from mms attachment or audio recorder)
                QkMediaPlayer.reset()

                // if leaving audio recording mode
                if (!it.audioMsgRecording) {
                    // ensure recording stopped and delete any recording file
                    FileUtils.deleteFile(MediaRecorderManager.stopRecording())
                    view.recordAudioStartStopRecording.onNext(false)
                }
            }

        // starting or stopping the recording of audio
        view.recordAudioStartStopRecording
            .autoDisposable(view.scope())
            .subscribe { start ->
                // if start recording
                if (start == true) {
                    view.recordAudioPlayerVisible.onNext(false)  // hide audio player

                    // check have permissions to record audio
                    if (permissionManager.hasRecordAudio().also {
                        if (!it) view.requestRecordAudioPermission()
                    }) {
                        // create bluetooth mic device manager
                        bluetoothMicManager?.close()
                        bluetoothMicManager = BluetoothMicManager(
                            context,
                            object : BluetoothMicManager.Callbacks {
                                override fun onNoDeviceFound() {
                                    // no bluetooth sco device found, use built-in mic
                                    this.onConnected(null)
                                }
                                override fun onDeviceFound(device: AudioDeviceInfo?) {
                                    // show bluetooth placeholder until bluetooth connected
                                    view.recordAudioMsgRecordVisible.onNext(false)
                                }
                                override fun onConnecting(device: AudioDeviceInfo?) { /* nothing */ }
                                override fun onConnected(device: AudioDeviceInfo?) {
                                    // show record button and chronometer, hide bluetooth placeholder
                                    view.recordAudioMsgRecordVisible.onNext(true)
                                    view.recordAudioChronometer.onNext(true)  // start chronometer
                                    MediaRecorderManager.startRecording(context, device)
                                }
                                override fun onDisconnected(device: AudioDeviceInfo?) {
                                    // if bluetooth disconnects, stop recording
                                    if (device != null) {
                                        view.recordAudioRecord.onNext(false)
                                    }
                                }
                            }
                        )
                        bluetoothMicManager?.startBluetoothDevice()
                    }
                } else {
                    // stop recording
                    bluetoothMicManager?.close()
                    view.recordAudioChronometer.onNext(false)  // stop chronometer
                    MediaRecorderManager.stopRecording()
                }
            }

        // record an audio message menu item or main mic icon
        view.recordAnAudioMessage
            .autoDisposable(view.scope())
            .subscribe {
                view.recordAudioStartStopRecording.onNext(true)  // start recording
                newState { copy( attaching = false, audioMsgRecording = true) }
            }

        // abort recording audio message button
        view.recordAudioAbort
            .observeOn(Schedulers.io())
            .autoDisposable(view.scope())
            .subscribe { newState { copy( audioMsgRecording = false) } }

        // main record/stop recording audio message button
        view.recordAudioRecord
            .autoDisposable(view.scope())
            .subscribe {
                if (!it) {  // stopped recording
                    view.recordAudioStartStopRecording.onNext(false)  // stop recording
                    view.recordAudioPlayerVisible.onNext(true)  // show audio player
                } else {  // started recording
                    FileUtils.deleteFile(MediaRecorderManager.uri)  // delete old recording file
                    view.recordAudioStartStopRecording.onNext(true)  // start new recording
                }
            }

        // attach recorded audio message button
        view.recordAudioAttach
            .autoDisposable(view.scope())
            .subscribe {
                MediaRecorderManager.stopRecording()

                try {
                    // create new filename for recorded file because leaving the recording ui
                    // will delete the original filename as a catch-all to not leave orphaned files
                    val (newUri, e) = FileUtils.create(
                        FileUtils.Location.Cache,
                        context,
                        "$AUDIO_FILE_PREFIX-${UUID.randomUUID()}$AUDIO_FILE_SUFFIX",
                        ""
                    )
                    if (e is Exception)
                        throw e

                    // rename recorded file to new name
                    FileUtils.renameTo(MediaRecorderManager.uri, newUri)

                    // attach newly named file to message
                    newState {
                        copy(
                            audioMsgRecording = false,
                            attachments = attachments + Attachment(context, newUri)
                        )
                    }
                }
                catch (e: Exception) { /* nothing */ }
            }

        // audio recording player play/pause button
        view.recordAudioPlayerPlayPause
            .autoDisposable(view.scope())
            .subscribe {
                when (it) {
                    QkMediaPlayer.PlayingState.Paused ->
                        view.recordAudioPlayerConfigUI.onNext(
                            QkMediaPlayer.PlayingState.Playing
                        )
                    QkMediaPlayer.PlayingState.Playing ->
                        view.recordAudioPlayerConfigUI.onNext(
                            QkMediaPlayer.PlayingState.Paused
                        )
                    else -> {
                        if (MediaRecorderManager.uri != Uri.EMPTY) {
                            QkMediaPlayer.setOnPreparedListener {
                                view.recordAudioPlayerConfigUI.onNext(
                                    QkMediaPlayer.PlayingState.Playing
                                )
                            }
                            QkMediaPlayer.setOnCompletionListener {
                                view.recordAudioPlayerConfigUI.onNext(
                                    QkMediaPlayer.PlayingState.Stopped
                                )
                            }

                            // start the media player play sequence
                            QkMediaPlayer.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .build()
                            )

                            QkMediaPlayer.reset()

                            QkMediaPlayer.setDataSource(context, MediaRecorderManager.uri)

                            QkMediaPlayer.prepareAsync()
                        }
                    }
                }
            }

        // Send a message when the send button is clicked, and disable editing mode if it's enabled
        view.sendIntent
            .observeOn(Schedulers.io())
            .withLatestFrom(
                view.textChangedIntent,
                state,
                conversation,
                selectedChips
            ) { _, body, state, conversation, chips ->
                if (!permissionManager.isDefaultSms()) {
                    view.requestDefaultSms()
                    return@withLatestFrom false
                }

                if (!permissionManager.hasSendSms()) {
                    view.requestSmsPermission()
                    return@withLatestFrom false
                }

                val delay = when (prefs.sendDelay.get()) {
                    Preferences.SEND_DELAY_SHORT -> 3000
                    Preferences.SEND_DELAY_MEDIUM -> 5000
                    Preferences.SEND_DELAY_LONG -> 10000
                    else -> 0
                }

                if (needsExactAlarm(delay, state.scheduled) && !permissionManager.hasExactAlarms()) {
                    view.showExactAlarmsNeeded()
                    return@withLatestFrom false
                }

                val subId = state.subscription?.subscriptionId ?: -1
                val conversationId = (conversation.id)
                val addresses = when (conversation.recipients.isNotEmpty()) {
                    true -> conversation.recipients.map { it.address }
                    false -> chips.map { chip -> chip.address }
                }
                val sendAsGroup = ((addresses.size > 1) && state.sendAsGroup)

                var scheduled = false

                when {
                    // Scheduling a message
                    state.scheduled != 0L -> {
                        addScheduledMessage.execute(
                            AddScheduledMessage.Params(
                                state.scheduled,
                                subId,
                                addresses,
                                sendAsGroup,
                                body.toString(),
                                state.attachments.map { it.uri },
                                conversationId
                        ),
                            onError = keepReplacedScheduled(),
                            onComplete = dropReplacedScheduled()
                    ).also {
                        newState { copy(scheduled = 0) }
                        showScheduledToast = true
                    }

                        scheduled = true
                    }

                    // send message
                    else -> {
                        sendNewMessage.execute(
                            SendNewMessage.Params(subId, 0, addresses, body.toString(),
                                sendAsGroup, state.attachments.toList(), delay),
                            onError = keepReplacedScheduled(),
                            onComplete = dropReplacedScheduled()
                        )
                    }
                }

                // clear the current message ready for new message composition
                view.clearCurrentMessageIntent.onNext(false)

                scheduled
            }
            .observeOn(AndroidSchedulers.mainThread())
            .doOnNext { scheduled ->
                view.focusMessage()

                if (showScheduledToast) {
                    if (permissionManager.hasExactAlarms()) {
                        context.makeToast(R.string.compose_scheduled_toast)
                    } else {
                        context.makeToast(R.string.compose_scheduled_toast_late, Toast.LENGTH_LONG)
                    }
                    showScheduledToast = false
                }
            }
            .autoDisposable(view.scope())
            .subscribe()

        // Navigate back
        view.optionsItemIntent
                .filter { it == android.R.id.home }
                .map { }
                .mergeWith(view.backPressedIntent)
                .withLatestFrom(state) { _, state ->
                    when {
                        state.selectedMessages > 0 -> view.clearSelection()
                        else -> newState { copy(hasError = true) }
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Delete the message
        view.confirmDeleteIntent
                // The messages the dialog asked about: the selection, or the one whose picture
                // menu was used (nothing is selected then).
                .withLatestFrom(conversation) { messages, conversation ->
                    deleteMessages.execute(DeleteMessages.Params(messages.toList(), conversation.id))
                }
                .autoDisposable(view.scope())
                .subscribe { view.clearSelection() }

        // clear the current message schedule, text and attachments
        view.clearCurrentMessageIntent
            .observeOn(AndroidSchedulers.mainThread())
            .withLatestFrom(state) { removeCacheFiles, state ->
                // remove attachments cache files if they exist and flagged to do so
                if (removeCacheFiles)
                    state.attachments.forEach { it.removeCacheFile() }

                view.setDraft("")
                newState {
                    copy(
                        editingMode = false,
                        attachments = listOf(),
                        scheduled = 0,
                    )
                }
            }
            .autoDisposable(view.scope())
            .subscribe()
    }

    /**
     * What to run once the edited copy of a scheduled message is safely on its way: take the
     * original off the schedule. Taken once, so a later message from the same screen leaves the
     * schedule alone. Its files stay where they are, as they always did on an edit: the copy
     * being sent may still be reading them.
     *
     * Only if the original is still on the schedule now. If its time came while it was being
     * edited it has gone out and been removed, and as ids are the highest plus one, the copy
     * about to be scheduled could be given its id: deleting by that id later would delete it.
     */
    private fun dropReplacedScheduled(): () -> Unit {
        val id = replacingScheduledId
        replacingScheduledId = -1L
        val pending = id >= 0 && scheduledMessageRepo.getScheduledMessage(id) != null
        return {
            if (pending) scheduledMessageRepo.deleteScheduledMessage(id)
            com.wanderwildwood.kotozute.interactor.ScheduledEdits.end(id)
        }
    }

    /**
     * What to run if the edited copy could not be scheduled or sent: the original is kept, and
     * it is no longer held back, so it goes when its time comes (or now, if that has passed).
     * Read before [dropReplacedScheduled] takes the id; the two are passed in that order.
     */
    private fun keepReplacedScheduled(): (Throwable) -> Unit {
        val id = replacingScheduledId
        return {
            if (id >= 0) {
                com.wanderwildwood.kotozute.interactor.ScheduledEdits.end(id)
                updateScheduledMessageAlarms.execute(Unit)
            }
        }
    }

    /**
     * Left without sending or scheduling the edited copy: the original is no longer held back.
     * The catch-up sends it if its time came during the edit, and arms its alarm if not.
     */
    override fun onCleared() {
        val id = replacingScheduledId
        if (id >= 0) {
            replacingScheduledId = -1L
            com.wanderwildwood.kotozute.interactor.ScheduledEdits.end(id)
            updateScheduledMessageAlarms.execute(Unit)
        }
        super.onCleared()
    }

}
