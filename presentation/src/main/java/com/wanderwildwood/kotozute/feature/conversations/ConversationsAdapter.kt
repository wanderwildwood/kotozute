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
package com.wanderwildwood.kotozute.feature.conversations

import android.content.Context
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.text.buildSpannedString
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.Navigator
import com.wanderwildwood.kotozute.common.base.QkBindingViewHolder
import com.wanderwildwood.kotozute.common.util.Colors
import com.wanderwildwood.kotozute.common.util.DateFormatter
import com.wanderwildwood.kotozute.common.util.extensions.resolveThemeColor
import com.wanderwildwood.kotozute.common.util.extensions.setTint
import com.wanderwildwood.kotozute.common.util.extensions.setVisible
import com.wanderwildwood.kotozute.databinding.ConversationListItemBinding
import com.wanderwildwood.kotozute.repository.ScheduledMessageRepository
import com.wanderwildwood.kotozute.util.PhoneNumberUtils
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.subjects.BehaviorSubject
import io.reactivex.subjects.Subject
import javax.inject.Inject
import com.wanderwildwood.kotozute.common.util.extensions.stopAnimatingItems

/**
 * The inbox, both rails.
 *
 * This used to be a RealmRecyclerViewAdapter over Conversation. It is a plain adapter now
 * because Signal threads are a different Realm class and cannot be merged in the database:
 * SyncRepositoryImpl.removeOldMessages() empties Conversation and Message on every full
 * sync, so Signal rows kept there would be destroyed by an ordinary re-sync.
 *
 * Rows on both rails are selectable, the same way: hold one to start choosing, tap more to
 * add them, then act from the bar. A Signal row is held in the selection by its negative
 * stable id, and the screen resolves it to its thread (see InboxSelection). Only SMS rows
 * are swipeable.
 */
class ConversationsAdapter @Inject constructor(
    private val colors: Colors,
    private val context: Context,
    private val dateFormatter: DateFormatter,
    private val scheduledMessageRepo: ScheduledMessageRepository,
    private val navigator: Navigator,
    private val phoneNumberUtils: PhoneNumberUtils,
    private val prefs: com.wanderwildwood.kotozute.util.Preferences
) : RecyclerView.Adapter<QkBindingViewHolder<ConversationListItemBinding>>() {
    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.stopAnimatingItems()
    }


    private val disposables = CompositeDisposable()

    val selectionChanges: Subject<List<Long>> = BehaviorSubject.create()
    private val selection = mutableListOf<Long>()

    var emptyView: View? = null
        set(value) {
            field = value
            updateEmptyView()
        }

    // Filter mode: 0=All, 1=Groups, 2=Unknown (no saved contacts)
    var filterMode: Int = 0
        set(value) {
            if (field != value) {
                field = value
                applyFilter()
            }
        }

    /**
     * The inbox, as opposed to the archive shelf: only the inbox's first tab leaves out groups
     * and message requests when they are kept to their own tabs (it is then called People).
     */
    var inbox: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                applyFilter()
            }
        }

    /**
     * A tap chooses the row instead of opening it -- Deleted, where what can be done is done to
     * the chosen rows. Opening one from there would read it, marking it read on its way out.
     */
    var chooseOnTap: Boolean = false

    private var source: List<InboxItem> = emptyList()
    private var items: List<InboxItem> = emptyList()

    init {
        setHasStableIds(true)
    }

    /**
     * Replaces the whole list. This notifies wholesale rather than by range: positions come
     * from two independent Realm collections merged by date, so Realm's own fine-grained
     * notifications would be describing the wrong indices.
     */
    fun updateData(data: List<InboxItem>?) {
        source = data.orEmpty()
        applyFilter()
    }

    private fun applyFilter() {
        // Deleted rows are dropped before anything reads a field off them. A list built
        // from live Realm objects can already contain a corpse by the time it arrives.
        val source = source.filter { it.isValid }
        items = source.filter { inTab(it, filterMode) }
        notifyDataSetChanged()
        updateEmptyView()
    }

    private fun inTab(item: InboxItem, tab: Int): Boolean = when (tab) {
        1 -> isGroup(item)
        2 -> isUnknown(item)
        // Groups and requests each have a tab of their own; with this on, that is the only
        // place they appear, and the first tab -- People, then, not All -- is one to one.
        // Without tabs there is one list, and nothing may be missing from it.
        else -> !(inbox && prefs.allOnlyPeople.get() && !prefs.hideTabs.get()) || !(isGroup(item) || isUnknown(item))
    }

    /**
     * Something unread under [tab], whichever tab is showing. With groups and requests kept
     * to their own tabs, a new message there has no row anywhere else to give it away, so the
     * tab's label carries the mark instead.
     */
    fun hasUnread(tab: Int): Boolean = source.any { it.isValid && isUnread(it) && inTab(it, tab) }

    // Unread on either half. A row standing for both rails that ignored an unread text
    // would quietly hide it: the text conversation has no row of its own any more.
    private fun isUnread(item: InboxItem): Boolean = when (item) {
        is InboxItem.Sms -> item.conversation.unread
        is InboxItem.Signal -> item.thread.unread > 0 || item.joined?.unread == true
    }

    // A Signal group is still a group; a Signal thread always has a counterpart, so it is
    // never "unknown" in the sense the Unknown tab means.
    private fun isGroup(item: InboxItem): Boolean = when (item) {
        is InboxItem.Sms -> item.conversation.recipients.size > 1
        is InboxItem.Signal -> item.thread.kind == "group"
    }

    // Message requests, both rails: a Signal conversation somebody not accepted started, and
    // a text one from somebody not in the address book that has never been answered. See
    // SmsRequests and SignalThread.request.
    private fun isUnknown(item: InboxItem): Boolean = when (item) {
        is InboxItem.Sms -> com.wanderwildwood.kotozute.feature.compose.SmsRequests.isRequest(prefs, item.conversation)
        is InboxItem.Signal -> item.thread.request
    }

    private fun updateEmptyView() {
        emptyView?.setVisible(items.isEmpty())
    }

    fun getItem(index: Int): InboxItem? = items.getOrNull(index)

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = getItem(position)?.stableId ?: -1

    override fun getItemViewType(position: Int): Int = when (val item = getItem(position)) {
        // Asked during the layout pass a deletion sets off, before the rebuilt list has
        // reached the adapter, so the row here may already be gone from the database.
        is InboxItem -> if (item.isValid && isUnread(item)) 1 else 0
        null -> 0
    }

    // ---- selection: both rails, by stable id ----------------------------------

    private fun toggleSelection(id: Long, force: Boolean = true): Boolean {
        if (!force && selection.isEmpty()) return false
        if (!selection.remove(id)) selection.add(id)
        selectionChanges.onNext(selection)
        return true
    }

    private fun isSelected(id: Long): Boolean = selection.contains(id)

    fun clearSelection() {
        selection.clear()
        selectionChanges.onNext(selection)
        notifyDataSetChanged()
    }

    fun toggleSelectAll() {
        val selectable = items.filter { it.isValid }.map { it.stableId }
        val needToSelectAll = selection.size != selectable.size
        selection.clear()
        if (needToSelectAll) selection.addAll(selectable)
        selectionChanges.onNext(selection)
        notifyDataSetChanged()
    }

    // ---- binding -------------------------------------------------------------

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): QkBindingViewHolder<ConversationListItemBinding> {
        val layoutInflater = LayoutInflater.from(parent.context)
        val binding = ConversationListItemBinding.inflate(layoutInflater, parent, false)
        val view = binding.root

        if (viewType == 1) {
            val textColorPrimary = parent.context.resolveThemeColor(android.R.attr.textColorPrimary)

            binding.title.setTypeface(binding.title.typeface, Typeface.BOLD)

            binding.snippet.setTypeface(binding.snippet.typeface, Typeface.BOLD)
            binding.snippet.setTextColor(textColorPrimary)
            binding.snippet.maxLines = 5

            binding.unread.isVisible = true

            binding.date.setTypeface(binding.date.typeface, Typeface.BOLD)
            binding.date.setTextColor(textColorPrimary)
        }

        return QkBindingViewHolder(binding).apply {
            view.setOnClickListener {
                if (chooseOnTap) {
                    getItem(adapterPosition)?.takeIf { it.isValid }?.let { item ->
                        toggleSelection(item.stableId)
                        view.isActivated = isSelected(item.stableId)
                    }
                    return@setOnClickListener
                }
                when (val item = getItem(adapterPosition)?.takeIf { it.isValid }) {
                    is InboxItem.Sms -> {
                        val conversation = item.conversation
                        when (toggleSelection(conversation.id, false)) {
                            true -> view.isActivated = isSelected(conversation.id)
                            false -> navigator.showConversation(
                                conversation.id, null, conversation.getTitle()
                            )
                        }
                    }
                    is InboxItem.Signal -> {
                        // Mid-selection a tap chooses it, as it does a text row.
                        if (toggleSelection(item.stableId, false)) {
                            view.isActivated = isSelected(item.stableId)
                            return@setOnClickListener
                        }
                        // Opens the rail the row is reporting. The row shows whichever half
                        // spoke last, so a row reading "Perfect, thank you!" -- a text --
                        // that opened the Signal side showed neither that message nor any
                        // reason it was named after it.
                        val joined = item.joined
                        if (item.textIsNewer && joined != null) {
                            navigator.showConversation(joined.id, null, joined.getTitle())
                        } else {
                            navigator.showSignalThread(item.thread.threadKey, signalTitle(item))
                        }
                    }
                    null -> Unit
                }
            }
            view.setOnLongClickListener {
                when (val item = getItem(adapterPosition)?.takeIf { it.isValid }) {
                    is InboxItem.Sms -> {
                        toggleSelection(item.conversation.id)
                        view.isActivated = isSelected(item.conversation.id)
                    }
                    // The same as a text row: it starts the selection, and the bar acts
                    // on every row chosen. It used to open a menu for this row alone,
                    // which left Signal rows the only ones that could not be chosen together.
                    is InboxItem.Signal -> {
                        toggleSelection(item.stableId)
                        view.isActivated = isSelected(item.stableId)
                    }
                    null -> Unit
                }
                true
            }
        }
    }

    // The whole service id used to be printed here, all thirty-six characters of it, while
    // a new message showed the first eight of the same person -- so one person read as two
    // different strangers depending on which list you met them in. See SignalName.
    private fun signalTitle(item: InboxItem.Signal): String = with(item.thread) {
        com.wanderwildwood.kotozute.signal.SignalName.of(
            name = title,
            number = counterpartNumber,
            serviceId = threadKey.substringAfter(":")
        )
    }

    override fun onBindViewHolder(
        holder: QkBindingViewHolder<ConversationListItemBinding>,
        position: Int
    ) {
        // A row whose conversation was deleted a moment ago is drawn blank rather than
        // read from; the rebuilt list is already on its way and will remove it.
        when (val item = getItem(position)?.takeIf { it.isValid } ?: return blank(holder)) {
            is InboxItem.Sms -> bindSms(holder, item)
            is InboxItem.Signal -> bindSignal(holder, item)
        }
    }

    /**
     * Whether the marker goes on SMS rows rather than Signal ones: only by choice, and only
     * in the one list, where the rails are mixed. See Preferences.markSmsRows.
     */
    private fun marksSms(): Boolean =
        prefs.markSmsRows.get() && prefs.signalEnabled.get() && prefs.signalWeave.get()

    private fun blank(holder: QkBindingViewHolder<ConversationListItemBinding>) {
        holder.containerView.isActivated = false
        holder.binding.rail.isVisible = false
        holder.binding.title.text = null
        holder.binding.date.text = null
        holder.binding.snippet.text = null
        holder.binding.scheduled.isVisible = false
        holder.binding.pinned.isVisible = false
    }

    private fun bindSms(
        holder: QkBindingViewHolder<ConversationListItemBinding>,
        item: InboxItem.Sms
    ) {
        val conversation = item.conversation

        // If the last message wasn't incoming, then the colour doesn't really matter anyway
        val lastMessage = conversation.lastMessage
        val recipient = when {
            conversation.recipients.size == 1 || lastMessage == null -> conversation.recipients.firstOrNull()
            else -> conversation.recipients.find { recipient ->
                phoneNumberUtils.compare(recipient.address, lastMessage.address)
            }
        }
        colors.theme(recipient)

        holder.containerView.isActivated = isSelected(conversation.id)
        holder.binding.rail.isVisible = marksSms()
        holder.binding.rail.setText(R.string.sms_rail_label)

        // The avatar is gone from the row, so there is nothing to fill.
        holder.binding.title.collapseEnabled = conversation.recipients.size > 1
        holder.binding.title.text = buildSpannedString {
            append(conversation.getTitle())
        }
        holder.binding.date.text = conversation.date.takeIf { it > 0 }?.let(dateFormatter::getConversationTimestamp)
        holder.binding.snippet.text = when {
            conversation.draft.isNotEmpty() -> context.getString(R.string.main_sender_draft, conversation.draft)
            conversation.me -> context.getString(R.string.main_sender_you, conversation.snippet)
            else -> conversation.snippet
        }

        // The preview in italics for a draft, and ⛔ upright otherwise. This only ever set italics,
        // so a row recycled from a draft kept them, and they landed on whatever conversation
        // scrolled into it: sometimes a message sent, sometimes one received. An unread row
        // (view type 1) keeps its bold either way.
        val bold = holder.itemViewType == 1
        val drafted = conversation.draft.isNotEmpty()
        holder.binding.snippet.setTypeface(
            Typeface.create(
                holder.binding.snippet.typeface,
                when {
                    drafted && bold -> Typeface.BOLD_ITALIC
                    drafted -> Typeface.ITALIC
                    bold -> Typeface.BOLD
                    else -> Typeface.NORMAL
                }
            )
        )

        // Get Scheduled Messages
        val disposable = scheduledMessageRepo
            .getScheduledMessagesForConversation(conversation.id)
            .asFlowable()
            .toObservable()
            .subscribe { messages ->
                holder.binding.scheduled.isVisible = messages.isNotEmpty()
            }
        disposables.add(disposable)

        holder.binding.pinned.isVisible = conversation.pinned
        holder.binding.unread.setTint(0xFF000000.toInt())
    }

    private fun bindSignal(
        holder: QkBindingViewHolder<ConversationListItemBinding>,
        item: InboxItem.Signal
    ) {
        val thread = item.thread

        holder.containerView.isActivated = isSelected(item.stableId)
        // A row joined to its texts opens in Signal, so it counts as Signal here too.
        holder.binding.rail.isVisible = !marksSms()
        holder.binding.rail.setText(R.string.signal_rail_label)

        holder.binding.title.collapseEnabled = false
        holder.binding.title.text = buildSpannedString { append(signalTitle(item)) }
        // Whichever half spoke last. A row that stands for both rails showing the older of
        // the two would be a row reporting the wrong thing about the conversation it names.
        val joined = item.joined
        holder.binding.date.text = item.sortDate.takeIf { it > 0 }
            ?.let(dateFormatter::getConversationTimestamp)
        // Reads the way an SMS row does, including the "You:" prefix, so the two rails
        // differ by the rail marker alone rather than by how much they tell you.
        holder.binding.snippet.text = when {
            item.textIsNewer && joined != null -> joined.snippet.orEmpty()
            thread.snippet.isBlank() && thread.unread > 0 -> context.resources.getQuantityString(
                R.plurals.signal_unread, thread.unread, thread.unread
            )
            thread.snippetOutgoing && thread.snippet.isNotBlank() ->
                context.getString(R.string.main_sender_you, thread.snippet)
            else -> thread.snippet
        }
        holder.binding.scheduled.isVisible = false
        holder.binding.pinned.isVisible = false
        holder.binding.unread.setTint(0xFF000000.toInt())
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        disposables.clear()
    }
}
