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
package com.wanderwildwood.kotozute.feature.main

import androidx.recyclerview.widget.ItemTouchHelper
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDisposable
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.Navigator
import com.wanderwildwood.kotozute.common.base.QkViewModel
import com.wanderwildwood.kotozute.extensions.mapNotNull
import com.wanderwildwood.kotozute.interactor.DeleteConversations
import com.wanderwildwood.kotozute.interactor.MarkAllSeen
import com.wanderwildwood.kotozute.interactor.MarkArchived
import com.wanderwildwood.kotozute.interactor.MarkPinned
import com.wanderwildwood.kotozute.interactor.MarkRead
import com.wanderwildwood.kotozute.interactor.MarkUnarchived
import com.wanderwildwood.kotozute.interactor.MarkUnpinned
import com.wanderwildwood.kotozute.interactor.MarkUnread
import com.wanderwildwood.kotozute.interactor.MigratePreferences
import com.wanderwildwood.kotozute.interactor.SpeakThreads
import com.wanderwildwood.kotozute.interactor.SyncContacts
import com.wanderwildwood.kotozute.interactor.SyncMessages
import com.wanderwildwood.kotozute.listener.ContactAddedListener
import com.wanderwildwood.kotozute.manager.PermissionManager
import com.wanderwildwood.kotozute.model.Conversation
import com.wanderwildwood.kotozute.model.EmojiSyncNeeded
import com.wanderwildwood.kotozute.model.SyncLog
import com.wanderwildwood.kotozute.repository.ConversationRepository
import io.realm.RealmResults
import com.wanderwildwood.kotozute.repository.EmojiReactionRepository
import com.wanderwildwood.kotozute.repository.MessageRepository
import com.wanderwildwood.kotozute.repository.SyncRepository
import com.wanderwildwood.kotozute.feature.conversations.InboxItem
import com.wanderwildwood.kotozute.feature.conversations.InboxSelection
import com.wanderwildwood.kotozute.model.SignalThread
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.util.DeletedFolder
import com.wanderwildwood.kotozute.util.Preferences
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.rxkotlin.plusAssign
import io.reactivex.schedulers.Schedulers
import io.realm.Realm
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class MainViewModel @Inject constructor(
    contactAddedListener: ContactAddedListener,
    markAllSeen: MarkAllSeen,
    migratePreferences: MigratePreferences,
    syncRepository: SyncRepository,
    private val conversationRepo: ConversationRepository,
    private val messageRepo: MessageRepository,
    private val deleteConversations: DeleteConversations,
    private val deleteConversationsNow: com.wanderwildwood.kotozute.interactor.DeleteConversationsNow,
    private val putBackConversations: com.wanderwildwood.kotozute.interactor.PutBackConversations,
    private val markArchived: MarkArchived,
    private val markPinned: MarkPinned,
    private val markRead: MarkRead,
    private val markUnarchived: MarkUnarchived,
    private val markUnpinned: MarkUnpinned,
    private val markUnread: MarkUnread,
    private val speakThreads: SpeakThreads,
    private val navigator: Navigator,
    private val permissionManager: PermissionManager,
    private val prefs: Preferences,
    private val reactions: EmojiReactionRepository,
    private val signalRepo: SignalRepository,
    private val syncContacts: SyncContacts,
    private val syncMessages: SyncMessages
) : QkViewModel<MainView, MainState>(
    MainState(page = Inbox(
        filter = prefs.conversationFilter.get()
    ))
) {
    private var lastArchivedThreadIds = listOf<Long>(0)
    private var lastArchivedSignalKeys = listOf<String>()

    /** The selected rows, copied off the list as the selection changes. See InboxSelection. */
    private var selectedRows = listOf<InboxSelection.Row>()

    // The inbox is merged from two live Realm collections. Signal cannot share Conversation
    // -- a full sync empties that table -- so the rails are joined here and re-merged
    // whenever either side changes.
    private var smsResults: RealmResults<Conversation>? = null
    private var signalResults: RealmResults<SignalThread>? = null
    private var showingArchived = false
    /** Deleted is bound, rather than the inbox or the archive. See [bindDeleted]. */
    private var showingDeleted = false

    private val smsListener =
        io.realm.RealmChangeListener<RealmResults<Conversation>> { refreshInbox() }
    private val signalListener =
        io.realm.RealmChangeListener<RealmResults<SignalThread>> { refreshInbox() }

    private fun bindInbox(archived: Boolean): List<InboxItem> {
        showingArchived = archived
        showingDeleted = false
        smsResults?.removeAllChangeListeners()
        smsResults = conversationRepo.getConversations(prefs.unreadAtTop.get(), archived)
            .also { it.addChangeListener(smsListener) }
        signalResults?.removeAllChangeListeners()
        signalResults = signalRepo.getThreads(archived)
            .also { it.addChangeListener(signalListener) }
        val items = mergedInbox()
        newState {
            when (val p = page) {
                is Inbox -> copy(page = p.copy(data = items))
                is Archived -> copy(page = p.copy(data = items))
                else -> this
            }
        }
        return items
    }

    /** The same two rails as [bindInbox], from Deleted. */
    private fun bindDeleted(): List<InboxItem> {
        showingArchived = false
        showingDeleted = true
        smsResults?.removeAllChangeListeners()
        smsResults = conversationRepo.getDeletedConversations()
            .also { it.addChangeListener(smsListener) }
        signalResults?.removeAllChangeListeners()
        signalResults = signalRepo.getDeletedThreads()
            .also { it.addChangeListener(signalListener) }
        val items = mergedInbox()
        newState {
            when (val p = page) {
                is Deleted -> copy(page = p.copy(data = items))
                else -> this
            }
        }
        return items
    }

    /**
     * Search both rails, in the order the SMS side already used: everything that matched by
     * name first, then everything that matched inside a conversation, most matches first.
     *
     * Signal is searched only when it is on and the two lists are woven. Kept apart, this
     * list is the SMS list and returning Signal hits in it would contradict the setting.
     */
    private fun searchBothRails(query: CharSequence): List<InboxSearchResult> {
        val sms = conversationRepo.searchConversations(query).map(InboxSearchResult::Sms)
        if (!prefs.signalEnabled.get() || !prefs.signalWeave.get()) return sms
        val hits = signalRepo.searchThreads(query.toString())
        // Every Signal thread, not only the matching ones. A person is offered as their
        // conversation whichever half the words were in -- offering the text half on its
        // own opens a screen the inbox no longer has a row for, holding half of what was
        // said. The same rule the list and the browser follow.
        val threadForConversation = buildMap {
            (signalRepo.getThreadsSnapshot(archived = false) +
                signalRepo.getThreadsSnapshot(archived = true)).forEach { thread ->
                joinedConversationId(thread)?.let { put(it, thread) }
            }
        }
        val textMatches = mutableMapOf<String, Int>()
        val unique = sms.filter { hit ->
            val thread = threadForConversation[hit.result.conversation.id]
            if (thread == null) true
            else {
                textMatches[thread.threadKey] =
                    (textMatches[thread.threadKey] ?: 0) + hit.messages
                false
            }
        }
        val matched = hits.mapTo(mutableSetOf()) { it.thread.threadKey }
        val signal = hits.map {
            InboxSearchResult.Signal(
                it.thread, it.messages + (textMatches[it.thread.threadKey] ?: 0), it.snippet
            )
        } + textMatches.mapNotNull { (key, found) ->
            // Matched only on the text side: still this person's conversation.
            if (key in matched) null
            else threadForConversation.values.firstOrNull { it.threadKey == key }
                ?.let { InboxSearchResult.Signal(it, found, it.snippet) }
        }
        return (unique + signal).sortedWith(compareBy({ it.messages > 0 }, { -it.messages }))
    }

    private fun selectedRow(item: InboxItem): InboxSelection.Row = when (item) {
        is InboxItem.Sms -> with(item.conversation) {
            InboxSelection.Row(
                id = id,
                pinned = pinned,
                muted = prefs.isTextQuiet(id),
                unread = unread,
                canAddContact = recipients.size == 1 && recipients.first()?.contact == null
            )
        }
        // The thread's own pin and mute, which are what the Signal conversation's menu shows.
        is InboxItem.Signal -> InboxSelection.Row(
            id = item.stableId,
            signalKey = item.thread.threadKey,
            joinedId = item.joined?.id,
            pinned = item.thread.pinned,
            muted = prefs.isSignalQuiet(item.thread.threadKey, item.thread.muted),
            unread = item.unread,
            textIsNewer = item.textIsNewer
        )
    }

    /**
     * One person action on each Signal thread, off the main thread: blocking reaches the
     * account over the network and the rest touch two databases. Told once if any failed.
     */
    private fun actOnSignal(view: MainView, keys: List<String>, action: SignalRepository.PersonAction) {
        if (keys.isEmpty()) return
        kotlin.concurrent.thread(isDaemon = true) {
            val failed = keys.count { key -> !signalRepo.actOnPerson(key, action) }
            if (failed > 0) AndroidSchedulers.mainThread().scheduleDirect { view.showSignalActionFailed() }
        }
    }

    private fun markEverythingRead() {
        val items = mergedInbox().filter(::isUnread)
        val smsIds = items.filterIsInstance<InboxItem.Sms>().map { it.conversation.id }
            .plus(items.filterIsInstance<InboxItem.Signal>().mapNotNull { it.joined?.id })
        if (smsIds.isNotEmpty()) markRead.execute(smsIds)
        // Signal threads are marked up to now rather than by id: a Signal read receipt says
        // "everything in this thread up to this moment", which is what this means.
        val now = System.currentTimeMillis()
        items.filterIsInstance<InboxItem.Signal>().forEach { item ->
            signalRepo.markRead(item.thread.threadKey, now)
        }
    }

    private fun mergedInbox(): List<InboxItem> {
        val sms = smsResults
            ?.takeIf { it.isValid && it.isLoaded }
            ?.map { InboxItem.Sms(it) }
            .orEmpty()
        // The archive shelf shows archived Signal threads, not none. Offering to archive
        // one while having nowhere to see it again would simply lose the conversation.
        val signal = when {
            !prefs.signalEnabled.get() -> emptyList()
            // Kept out of this list on purpose; they have their own, reached by the badge.
            // Not out of Deleted, which is the only place a deleted one can be seen at all.
            !prefs.signalWeave.get() && !showingDeleted -> emptyList()
            else -> signalResults
                ?.takeIf { it.isValid && it.isLoaded }
                ?.map { InboxItem.Signal(it) }
                .orEmpty()
        }
        // One person, one row. Where a Signal thread and a text conversation are the same
        // person, the text one is dropped and the Signal row stands for both -- opening it
        // shows the whole conversation, either rail, in time order. Without this the inbox
        // lists the same person twice and neither row is the conversation.
        val joins = if (signal.isEmpty()) emptyMap() else joinedConversations(signal)
        val unique = sms.filterNot { it.conversation.id in joins.values.map { c -> c.id } }
        val merged = signal.map { item ->
            joins[item.stableId]?.let { item.copy(joined = it) } ?: item
        }

        // Pinned first on both rails, then unread when "Unread at the top" is on, then newest.
        // A pin is a choice made about one conversation and outranks a new message in another;
        // sorting the woven list by pin and date alone undid the unread setting entirely.
        val unreadFirst = prefs.unreadAtTop.get()
        return (unique + merged).sortedWith(
            compareByDescending<InboxItem> { it.pinned }
                .thenByDescending { unreadFirst && it.unread }
                .thenByDescending { it.sortDate }
        )
    }

    /** The text conversation a Signal thread stands for; the phone's one joining rule. */
    private fun joinedConversationId(thread: com.wanderwildwood.kotozute.model.SignalThread): Long? =
        runCatching { signalRepo.linkedConversationId(thread.threadKey) }.getOrNull()
            ?: numberFor(thread)?.let { number ->
                runCatching { conversationRepo.getConversation(listOf(number))?.id }.getOrNull()
            }

    /**
     * The number to match a Signal thread on.
     *
     * Note to Self is the one thread whose counterpart is the account itself, and it carries
     * no number at all -- while the text conversation somebody keeps with their own number
     * is the same conversation with themselves. Nothing but the account's own number links
     * the two.
     */
    private fun numberFor(thread: com.wanderwildwood.kotozute.model.SignalThread): String? {
        thread.counterpartNumber.takeIf { it.isNotBlank() }?.let { return it }
        if (thread.kind != "direct") return null
        // The copy, not the store: this runs on the main thread on every rebuild of the list,
        // and reading the store here held the first screen until it had opened -- about 1.5 s
        // of a cold start. Before the first copy exists Note to Self is simply not joined yet.
        val (self, selfAci) = runCatching { signalRepo.selfCached() }.getOrNull() ?: return null
        return if (thread.counterpartUuid == selfAci) self else null
    }

    /**
     * The text conversations that a Signal thread already stands for.
     *
     * One indexed lookup per Signal thread rather than a comparison of every pair: a linked
     * device has few Signal threads and an address book has many conversations, and this runs
     * on every rebuild of the list.
     */
    private fun joinedConversations(
        signal: List<InboxItem.Signal>
    ): Map<Long, com.wanderwildwood.kotozute.model.Conversation> =
        buildMap {
            signal.forEach { item ->
                if (!item.isValid) return@forEach
                val thread = item.thread
                val byHand = runCatching { signalRepo.linkedConversationId(thread.threadKey) }
                    .getOrNull()
                    ?.let { id -> runCatching { conversationRepo.getConversation(id) }.getOrNull() }
                val byNumber = byHand ?: numberFor(thread)?.let { number ->
                    runCatching { conversationRepo.getConversation(listOf(number)) }.getOrNull()
                }
                // Only a half on the same shelf. A text conversation in Deleted is not the text
                // half of a Signal row in the inbox -- its snippet and unread would show through
                // a row it is meant to be out of -- and the other way round in Deleted.
                byNumber?.takeIf { it.isValid && (it.deletedAt > 0) == showingDeleted }
                    ?.let { put(item.stableId, it) }
            }
        }

    /** Unread on either rail; the two carry it differently. */
    private fun isUnread(item: InboxItem): Boolean = when (item) {
        is InboxItem.Sms -> item.conversation.unread
        // Either half: one row now stands for both, and "mark everything read" that left
        // an unread text behind would leave a badge with no row to explain it.
        is InboxItem.Signal -> item.thread.unread > 0 || item.joined?.unread == true
    }

    private fun refreshInbox() {
        val items = mergedInbox()
        val anyUnread = items.any(::isUnread)
        // One emission, not two. Every state change redraws the list, and on e-ink a
        // needless full-panel repaint is the expensive kind of mistake.
        newState {
            when (val p = page) {
                is Inbox -> copy(hasUnread = anyUnread, page = p.copy(data = items))
                is Archived -> copy(hasUnread = anyUnread, page = p.copy(data = items))
                // Deleted's unread is not the inbox's: Mark all read is not offered there.
                is Deleted -> copy(page = p.copy(data = items))
                else -> copy(hasUnread = anyUnread)
            }
        }
    }

    init {
        // The initial state cannot build this: the list is merged from two collections.
        newState { copy(page = Inbox(filter = prefs.conversationFilter.get(), data = bindInbox(false))) }

        disposables += prefs.signalEnabled.asObservable()
                .subscribe { refreshInbox() }

        disposables += prefs.signalWeave.asObservable()
                .subscribe { refreshInbox() }

        disposables += io.reactivex.Observable.combineLatest(
                prefs.signalEnabled.asObservable(),
                prefs.signalWeave.asObservable()
        ) { enabled, weave -> enabled && !weave }
                .distinctUntilChanged()
                .subscribe { separate -> newState { copy(separateSignalList = separate) } }

        // Bind whichever shelf the page is showing. Leaving Archived by a route that does
        // not rebind used to leave its rows on an inbox that no longer contained them;
        // following the page is one rule instead of one per exit path.
        disposables += state
                .map { it.page is Archived }
                .distinctUntilChanged()
                .subscribe { archived -> if (archived != showingArchived) bindInbox(archived) }
        disposables += state
                .map { it.page is Deleted }
                .distinctUntilChanged()
                // Out of Deleted is back to the inbox: Archived is only reached by its own
                // intent, which binds the archive itself before this runs.
                .subscribe { deleted ->
                    if (deleted && !showingDeleted) bindDeleted()
                    else if (!deleted && showingDeleted) bindInbox(false)
                }

        disposables += deleteConversations
        disposables += deleteConversationsNow
        disposables += putBackConversations
        disposables += markAllSeen
        disposables += markArchived
        disposables += markUnarchived
        disposables += migratePreferences
        disposables += syncContacts
        disposables += syncMessages

        // Show the syncing UI
        disposables += syncRepository.syncProgress
                .sample(16, TimeUnit.MILLISECONDS)
                .distinctUntilChanged()
                .subscribe { syncing -> newState { copy(syncing = syncing) } }

        // Show the rating UI
        // Migrate the preferences from 2.7.3
        migratePreferences.execute(Unit)


        // If we have all permissions and we've never run a sync, run a sync. This will be the case
        // when upgrading from 2.7.3, or if the app's data was cleared
        val lastSync = Realm.getDefaultInstance().use { realm -> realm.where(SyncLog::class.java)?.max("date") ?: 0 }
        if (lastSync == 0 && permissionManager.isDefaultSms() && permissionManager.hasReadSms() && permissionManager.hasContacts()) {
            syncMessages.execute(Unit)
        }

        // This is only used when we update to a version that newly supports emoji reactions
        Realm.getDefaultInstance().executeTransactionAsync { realm ->
            val emojiSyncNeeded = realm.where(EmojiSyncNeeded::class.java).findFirst()
            if (emojiSyncNeeded != null) {
                reactions.deleteAndReparseAllEmojiReactions(realm)
                emojiSyncNeeded.deleteFromRealm()
            }
        }

        // Sync contacts when we detect a change
        if (permissionManager.hasContacts()) {
            disposables += contactAddedListener.listen()
                    .debounce(1, TimeUnit.SECONDS)
                    .subscribeOn(Schedulers.io())
                    .subscribe { syncContacts.execute(Unit) }
        }

        markAllSeen.execute(Unit)
    }

    override fun bindView(view: MainView) {
        super.bindView(view)

        // The SMS permissions are granted by the role, not by us -- dumpsys shows them
        // GRANTED_BY_ROLE on the default app -- so taking the role is still the best first
        // question and the only one worth asking here. But it used to be the ONLY question:
        // this was a single `when`, and on a phone where we are not the default app its
        // first branch swallowed the second, so we never asked for READ_SMS or contacts
        // either. Then the first tap on a conversation read the SMS provider without them
        // and the SecurityException took the whole app down. Hence the second ask below,
        // once the role screen has closed.
        //
        // Not once the texting line has been hidden: that is the same question. And unasked
        // for, so a refusal Android makes itself is left at that -- see DefaultSmsRequest.
        if (!permissionManager.isDefaultSms()) {
            if (prefs.askDefaultSms.get()) view.requestDefaultSms(tapped = false)
        } else if (!permissionManager.hasReadSms() || !permissionManager.hasContacts()) {
            view.requestPermissions()
        }


        // when unreadAtTop preference changes, reload the model view data to refresh view.
        // Keeping groups and unknown senders to their own tabs changes the first tab's rows and
        // its name, so it reloads the same way.
        io.reactivex.Observable.merge(
            prefs.unreadAtTop.asObservable().skip(1),
            prefs.allOnlyPeople.asObservable().skip(1),
            prefs.hideTabs.asObservable().skip(1)
        )
            .debounce(400, TimeUnit.MILLISECONDS)
            .observeOn(AndroidSchedulers.mainThread())
            .withLatestFrom(state) { _, state ->
                if (state.page is Inbox)
                    newState {
                        copy(page = Inbox(filter = prefs.conversationFilter.get(), data = bindInbox(false)))
                    }
                else if (state.page is Archived)
                    newState {
                        copy(page = Inbox(data = bindInbox(false)))
                    }
            }
            .autoDisposable(view.scope())
            .subscribe()

        // If the default SMS state changes, reflect it in the State
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .observeOn(Schedulers.io())
            .map { permissionManager.isDefaultSms() }
            .distinctUntilChanged()
            .doOnNext { defaultSms -> newState { copy(defaultSms = defaultSms) } }
            .autoDisposable(view.scope())
            .subscribe()

        // Ask for the permissions ourselves if the role didn't bring them. The first resume
        // is our own, underneath the role screen we just opened, so it is skipped; the next
        // one is the user coming back from it. Asked once per screen, because a second
        // dialog after a considered "no" is nagging, and the banner along the bottom is
        // still there to be tapped.
        var askedForPermissions = false
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .skip(1)
            .filter { !askedForPermissions }
            .filter { !permissionManager.hasReadSms() || !permissionManager.hasContacts() }
            .doOnNext { askedForPermissions = true }
            .autoDisposable(view.scope())
            .subscribe { view.requestPermissions() }

        // If the SMS Permission state changes, reflect it in the State
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .observeOn(Schedulers.io())
            .map { permissionManager.hasReadSms() }
            .distinctUntilChanged()
            .doOnNext { smsPermission -> newState { copy(smsPermission = smsPermission) } }
            .autoDisposable(view.scope())
            .subscribe()

        // If the Contacts Permission state changes, reflect it in the State
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .observeOn(Schedulers.io())
            .map { permissionManager.hasContacts() }
            .distinctUntilChanged()
            .doOnNext { contactPermission -> newState { copy(contactPermission = contactPermission) } }
            .autoDisposable(view.scope())
            .subscribe()

        // If the Notifications Permission state changes, reflect it in the State
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .observeOn(Schedulers.io())
            .map { permissionManager.hasNotifications() }
            .distinctUntilChanged()
            .doOnNext { notificationPermission -> newState { copy(notificationPermission = notificationPermission) } }
            .autoDisposable(view.scope())
            .subscribe()

        // If we go from not having all SMS permissions to having them, sync messages
        view.activityResumedIntent
            .filter { resumed -> resumed }
            .observeOn(Schedulers.io())
            .map { permissionManager.isDefaultSms() && permissionManager.hasReadSms() && permissionManager.hasContacts() }
            .distinctUntilChanged()
            .skip(1)
            .filter { hasAllPermissions -> hasAllPermissions }
            .autoDisposable(view.scope())
            .subscribe { syncMessages.execute(Unit) }

        // Launch screen from intent
        view.onNewIntentIntent
                .autoDisposable(view.scope())
                .subscribe { intent ->
                    when {
                        intent.getBooleanExtra("showArchived", false) -> {
                            newState { copy(page = Archived(data = bindInbox(true))) }
                        }
                        intent.getBooleanExtra("showDeleted", false) -> {
                            newState { copy(page = Deleted(data = bindDeleted())) }
                        }
                        intent.getStringExtra("screen") == "compose" -> {
                            navigator.showConversation(intent.getLongExtra("threadId", 0))
                        }
                        intent.getStringExtra("screen") == "blocking" -> {
                            navigator.showBlockedConversations()
                        }
                    }
                }

        view.queryChangedIntent
                .debounce(200, TimeUnit.MILLISECONDS)
                .observeOn(AndroidSchedulers.mainThread())
                .map { query -> query.trim() }
                .withLatestFrom(state) { query, state ->
                    if (query.isEmpty() && state.page is Searching) {
                        newState { copy(page = Inbox(filter = prefs.conversationFilter.get(), data = bindInbox(false))) }
                    }
                    query
                }
                .filter { query -> query.length >= 2 }
                .distinctUntilChanged()
                .doOnNext {
                    newState {
                        val page = (page as? Searching) ?: Searching()
                        copy(page = page.copy(loading = true))
                    }
                }
                .observeOn(Schedulers.io())
                .map(::searchBothRails)
                .autoDisposable(view.scope())
                .subscribe { data -> newState { copy(page = Searching(loading = false, data = data)) } }

        view.activityResumedIntent
                .filter { resumed -> !resumed }
                .switchMap {
                    // Take until the activity is resumed
                    prefs.keyChanges
                            .filter { key -> key.contains("theme") }
                            .map { true }
                            .mergeWith(prefs.autoColor.asObservable().skip(1))
                            .doOnNext { view.themeChanged() }
                            .takeUntil(view.activityResumedIntent.filter { resumed -> resumed })
                }
                .autoDisposable(view.scope())
                .subscribe()

        view.composeIntent
                .autoDisposable(view.scope())
                .subscribe { navigator.showCompose() }

        view.settingsIntent
                .autoDisposable(view.scope())
                .subscribe { navigator.showSettings() }

        // Handle filter changes
        view.filterChangedIntent
                .doOnNext { filter ->
                    prefs.conversationFilter.set(filter)
                    newState {
                        val page = (page as? Inbox) ?: Inbox()
                        copy(page = page.copy(filter = filter, data = mergedInbox()))
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Where every back goes from anywhere that is not the inbox. Written once because
        // the arrow and the hardware key have to agree, and they stopped agreeing the last
        // time this was two copies.
        fun showInbox() {
            val filter = prefs.conversationFilter.get()
            newState {
                copy(page = Inbox(filter = filter, data = mergedInbox()))
            }
        }

        view.homeIntent
                .withLatestFrom(state) { _, state ->
                    when {
                        state.page is Searching -> view.clearSearch()
                        state.page is Inbox && state.page.selected > 0 -> view.clearSelection()
                        state.page is Archived && state.page.selected > 0 -> view.clearSelection()
                        state.page is Deleted && state.page.selected > 0 -> view.clearSelection()
                        state.page is Deleted -> showInbox()
                        // The back arrow Archived draws in its corner, and it goes to the
                        // inbox. It used to go to Settings, on the reasoning that Settings is
                        // where Archived is reached from — which is true and still made a trap:
                        // Settings opens Archived, Archived went back to Settings, and there was
                        // no way to the messages from either. Archived is a page of this screen
                        // rather than a child of Settings, so back out of it is back to the list.
                        state.page is Archived -> showInbox()
                        else -> Unit
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // The back press, and nothing else. The other destinations this used to carry were the
        // drawer's rows, and they are reached from the Settings screen now.
        view.navigationIntent
                .withLatestFrom(state) { _, state ->
                    when {
                        state.page is Searching -> view.clearSearch()
                        state.page is Inbox && state.page.selected > 0 -> view.clearSelection()
                        state.page is Archived && state.page.selected > 0 -> view.clearSelection()
                        state.page is Deleted && state.page.selected > 0 -> view.clearSelection()
                        // Archived included: the same place the arrow in the corner goes. A
                        // screen whose two backs disagree is a defect, and one whose two backs
                        // agree on somewhere you cannot leave is a worse one.
                        state.page !is Inbox -> showInbox()
                        // From Groups or Unknown, back goes to the first tab; only back from
                        // the first tab leaves the app.
                        state.page is Inbox && state.page.filter != 0 -> {
                            prefs.conversationFilter.set(0)
                            newState {
                                val page = (page as? Inbox) ?: Inbox()
                                copy(page = page.copy(filter = 0, data = mergedInbox()))
                            }
                        }
                        // Already at the root with nothing to dismiss: let the system have it.
                        else -> newState { copy(hasError = true) }
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Mark all read, both rails. The SMS side goes through the same interactor a
        // selection would, so notifications and the badge are updated the one way; the
        // Signal side goes straight to its repository.
        //
        // Stays on the main thread. The inbox is RealmResults belonging to this thread's
        // Realm, and reading it anywhere else throws "Realm accessed from incorrect
        // thread" -- which, with no onError handler, is swallowed into System.err and
        // leaves a menu item that silently does nothing. Both writers move themselves off:
        // the interactor schedules its own work, and SignalRepository.markRead runs off
        // the looper internally.
        view.optionsItemIntent
            .filter { itemId -> itemId == R.id.markAllRead }
            .autoDisposable(view.scope())
            // Then the selection goes, as after every other entry in this menu. Left standing,
            // the screen looked as if nothing had been done while the whole inbox had been read.
            .subscribe {
                markEverythingRead()
                view.clearSelection()
            }

        view.optionsItemIntent
            .filter { itemId -> itemId == R.id.select_all }
            .autoDisposable(view.scope())
            .subscribe { view.toggleSelectAll() }

        // Every action below acts on the whole selection, both rails. Text rows go through
        // the interactors they always did; Signal rows through SignalRepository.actOnPerson,
        // the same per-person rule the browser uses, so a Signal row that stands for a
        // joined text conversation still takes that half with it.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.archive }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    if (chosen.sms.isNotEmpty()) markArchived.execute(chosen.sms)
                    actOnSignal(view, chosen.signal, SignalRepository.PersonAction.ARCHIVE)
                    lastArchivedThreadIds = chosen.sms
                    lastArchivedSignalKeys = chosen.signal
                    view.showArchivedSnackbar(chosen.sms.size + chosen.signal.size, true)
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.unarchive }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    if (chosen.sms.isNotEmpty()) markUnarchived.execute(chosen.sms)
                    actOnSignal(view, chosen.signal, SignalRepository.PersonAction.UNARCHIVE)
                    view.showArchivedSnackbar(chosen.sms.size + chosen.signal.size, false)
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Deleting a text conversation needs the default SMS app; a Signal-only selection
        // does not, and is not stopped for it.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.delete }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids -> ids }
                .filter { ids ->
                    ids.none { it > 0 } ||
                        permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() }
                }
                .autoDisposable(view.scope())
                .subscribe { ids ->
                    view.showDeleteDialog(
                        ids, ids.any(InboxItem::isSignalId), DeletedFolder.holdsDelete(prefs.keepDeleted.get())
                    )
                }

        // Deleted's two actions. Put back returns each conversation whole, both halves of a
        // joined row; Delete now is the final delete, and asks first because it is.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.putBack }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    val texts = chosen.sms + chosen.joined
                    if (texts.isNotEmpty()) putBackConversations.execute(texts)
                    actOnSignal(view, chosen.signal, SignalRepository.PersonAction.PUT_BACK)
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.deleteNow }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids -> ids }
                // As Delete: a text conversation leaves the phone's SMS store only for the
                // default SMS app, and any other app's delete there is ignored without a word.
                .filter { ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    (chosen.sms + chosen.joined).isEmpty() ||
                        permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() }
                }
                .autoDisposable(view.scope())
                .subscribe { ids -> view.showDeleteNowDialog(ids, ids.any(InboxItem::isSignalId)) }

        view.confirmDeleteNowIntent
                .autoDisposable(view.scope())
                .subscribe { ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    val texts = chosen.sms + chosen.joined
                    if (texts.isNotEmpty()) deleteConversationsNow.execute(texts)
                    actOnSignal(view, chosen.signal, SignalRepository.PersonAction.DELETE_NOW)
                    view.clearSelection()
                }

        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.add }
                .withLatestFrom(view.conversationsSelectedIntent) { _, conversations -> conversations }
                .doOnNext { view.clearSelection() }
                .filter { conversations -> conversations.size == 1 }
                .map { conversations -> conversations.first() }
                .mapNotNull(conversationRepo::getConversation)
                .map { conversation -> conversation.recipients }
                .mapNotNull { recipients -> recipients[0]?.address?.takeIf { recipients.size == 1 } }
                .doOnNext(navigator::addContact)
                .autoDisposable(view.scope())
                .subscribe()

        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.pin || itemId == R.id.unpin }
                .withLatestFrom(view.conversationsSelectedIntent) { itemId, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    val pin = itemId == R.id.pin
                    if (chosen.sms.isNotEmpty()) {
                        if (pin) markPinned.execute(chosen.sms) else markUnpinned.execute(chosen.sms)
                    }
                    actOnSignal(
                        view, chosen.signal,
                        if (pin) SignalRepository.PersonAction.PIN else SignalRepository.PersonAction.UNPIN
                    )
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Muting a conversation is turning its notifications off, which this app has
        // always been able to do -- it was three screens down, under the conversation's
        // own notification settings, where nobody would think to look for something they
        // wanted to do in a hurry. Same switch, reachable from the selection.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.mute || itemId == R.id.unmute }
                .withLatestFrom(view.conversationsSelectedIntent) { itemId, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    val notify = itemId == R.id.unmute
                    chosen.sms.forEach { id -> prefs.setTextQuiet(id, !notify) }
                    actOnSignal(
                        view, chosen.signal,
                        if (notify) SignalRepository.PersonAction.UNMUTE else SignalRepository.PersonAction.MUTE
                    )
                    // Said the way the Signal conversation says it: on muting only, and only
                    // when text conversations are among the rows, so a selection of Signal
                    // rows alone stays as quiet as it was.
                    if (!notify && chosen.sms.isNotEmpty()) view.showMuted(chosen.sms.size + chosen.signal.size)
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Read the way Mark all read reads a Signal row: the thread up to now, and the text
        // conversation joined to it, since the row's unread mark is either half.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.read }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids -> InboxSelection.split(ids, selectedRows) }
                .filter { chosen ->
                    chosen.sms.isEmpty() ||
                        permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() }
                }
                .autoDisposable(view.scope())
                .subscribe { chosen ->
                    val texts = chosen.sms + chosen.joined
                    if (texts.isNotEmpty()) markRead.execute(texts)
                    val now = System.currentTimeMillis()
                    chosen.signal.forEach { key -> signalRepo.markRead(key, now) }
                    view.clearSelection()
                }

        // One half per row, the one InboxSelection.unreadTargets picks. The Signal half goes to
        // markUnread directly rather than through actOnPerson, which would mark a linked text
        // half unread as well and leave the row bold after the half that opens was read.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.unread }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids ->
                    InboxSelection.unreadTargets(ids, selectedRows, messageRepo::hasIncoming, signalRepo::hasIncoming)
                }
                .filter { chosen ->
                    chosen.sms.isEmpty() ||
                        permissionManager.isDefaultSms().also { if (!it) view.requestDefaultSms() }
                }
                .autoDisposable(view.scope())
                .subscribe { chosen ->
                    if (chosen.sms.isNotEmpty()) markUnread.execute(chosen.sms)
                    chosen.signal.forEach(signalRepo::markUnread)
                    view.clearSelection()
                }

        // A text block goes through the blocking dialog as it always has. Blocking on Signal
        // reaches the account and stops the joined texts too, so it asks first -- the row's
        // own menu used to arm and ask for a second tap for the same reason.
        view.optionsItemIntent
                .filter { itemId -> itemId == R.id.block }
                .withLatestFrom(view.conversationsSelectedIntent) { _, ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    if (chosen.sms.isNotEmpty()) view.showBlockingDialog(chosen.sms, true)
                    if (chosen.signal.isNotEmpty()) {
                        val keys = chosen.signal
                        view.confirmSignalBlock(keys.size) {
                            actOnSignal(view, keys, SignalRepository.PersonAction.BLOCK)
                        }
                    }
                    view.clearSelection()
                }
                .autoDisposable(view.scope())
                .subscribe()

        view.optionsItemIntent
            .filter { itemId -> itemId == R.id.rename }
            .withLatestFrom(view.conversationsSelectedIntent) { _, conversationIds -> conversationIds.first() }
            .filter { conversationId -> conversationId > 0 }
            .mapNotNull { conversationId -> conversationRepo.getConversation(conversationId) }
            .autoDisposable(view.scope())
            .subscribe { conversation -> view.showRenameDialog(conversation.name) }

        view.conversationsSelectedIntent
                .withLatestFrom(state) { selection, state ->
                    val shown = when (state.page) {
                        is Inbox -> state.page.data
                        is Archived -> state.page.data
                        is Deleted -> state.page.data
                        else -> null
                    }.orEmpty()
                    selectedRows = selection.mapNotNull { id ->
                        val item = shown.firstOrNull { it.isValid && it.stableId == id }
                            ?: conversationRepo.takeIf { id > 0 }?.getConversation(id)?.let { InboxItem.Sms(it) }
                        item?.takeIf { it.isValid }?.let(::selectedRow)
                    }
                    val offer = InboxSelection.offer(selectedRows)
                    val selected = selection.size

                    when (state.page) {
                        is Inbox -> {
                            val page = state.page.copy(addContact = offer.addContact, markPinned = offer.pin,
                                markMuted = offer.mute, markRead = offer.read, rename = offer.rename, selected = selected)
                            newState { copy(page = page) }
                        }

                        is Archived -> {
                            val page = state.page.copy(addContact = offer.addContact, markPinned = offer.pin,
                                markMuted = offer.mute, markRead = offer.read, rename = offer.rename, selected = selected)
                            newState { copy(page = page) }
                        }

                        is Deleted -> newState { copy(page = state.page.copy(selected = selected)) }

                        is Searching -> {} // Ignore
                        else -> {}
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()

        // Delete the conversation. The ids may come from the selection or from a swipe; a
        // swipe is only ever on a text row, so it needs nothing from selectedRows.
        view.confirmDeleteIntent
                .autoDisposable(view.scope())
                .subscribe { ids ->
                    val chosen = InboxSelection.split(ids, selectedRows)
                    if (chosen.sms.isNotEmpty()) deleteConversations.execute(chosen.sms)
                    actOnSignal(view, chosen.signal, SignalRepository.PersonAction.DELETE)
                    view.clearSelection()
                }

        view.renameConversationIntent
            .withLatestFrom(view.conversationsSelectedIntent) { newConversationName, selectedConversationIds ->
                Pair(newConversationName, selectedConversationIds.first())
            }
            .doOnNext { view.clearSelection() }
            .map { newNameAndConversationId ->
                conversationRepo.setConversationName(
                    newNameAndConversationId.second,
                    newNameAndConversationId.first
                )
                    .subscribeOn(Schedulers.io())
                    .observeOn(AndroidSchedulers.mainThread())
            }
            .flatMapCompletable { it }
            .autoDisposable(view.scope())
            .subscribe()

        view.swipeConversationIntent
                .autoDisposable(view.scope())
                .subscribe { (threadId, direction) ->
                    val action =
                        if (direction == ItemTouchHelper.RIGHT) prefs.swipeRight.get()
                        else prefs.swipeLeft.get()
                    when (action) {
                        Preferences.SWIPE_ACTION_ARCHIVE ->
                            markArchived.execute(listOf(threadId)) {
                                lastArchivedThreadIds = listOf(threadId)
                                lastArchivedSignalKeys = listOf()
                                view.showArchivedSnackbar(1, true)
                            }
                        Preferences.SWIPE_ACTION_DELETE ->
                            view.showDeleteDialog(
                                listOf(threadId), toFolder = DeletedFolder.holdsDelete(prefs.keepDeleted.get())
                            )
                        Preferences.SWIPE_ACTION_BLOCK ->
                            view.showBlockingDialog(listOf(threadId), true)
                        Preferences.SWIPE_ACTION_CALL -> {
                            (
                                messageRepo.getMessagesSync(threadId).lastOrNull { !it.isMe() }
                                    ?.address // most recent non-me msg address
                                ?: conversationRepo.getConversation(threadId)
                                    ?.recipients?.firstOrNull()?.address  // first recipient in convo
                            )?.let(navigator::makePhoneCall)
                        }
                        Preferences.SWIPE_ACTION_READ -> markRead.execute(listOf(threadId))
                        Preferences.SWIPE_ACTION_UNREAD -> markUnread.execute(listOf(threadId))
                        Preferences.SWIPE_ACTION_SPEAK -> speakThreads.execute(listOf(threadId))
                    }
                }

        view.undoArchiveIntent
                .autoDisposable(view.scope())
                .subscribe {
                    if (lastArchivedThreadIds.isNotEmpty()) markUnarchived.execute(lastArchivedThreadIds.toList())
                    actOnSignal(view, lastArchivedSignalKeys, SignalRepository.PersonAction.UNARCHIVE)
                    lastArchivedThreadIds = listOf()
                    lastArchivedSignalKeys = listOf()
                }

        prefs.askDefaultSms.asObservable()
                .autoDisposable(view.scope())
                .subscribe { ask -> newState { copy(askDefaultSms = ask) } }

        // Only the texting line has a Hide; the others are what the app cannot work without.
        view.snackbarHideIntent
                .autoDisposable(view.scope())
                .subscribe { prefs.askDefaultSms.set(false) }

        view.snackbarButtonIntent
                .withLatestFrom(state) { _, state ->
                    when {
                        !state.defaultSms && state.askDefaultSms -> view.requestDefaultSms()
                        !state.smsPermission && state.askDefaultSms -> view.requestPermissions()
                        !state.contactPermission -> view.requestPermissions()
                        !state.notificationPermission -> {
                            if (prefs.hasAskedForNotificationPermission.get()) {
                                navigator.showPermissions()
                            } else {
                                prefs.hasAskedForNotificationPermission.set(true)
                                view.requestPermissions()
                            }
                        }
                    }
                }
                .autoDisposable(view.scope())
                .subscribe()
    }

}