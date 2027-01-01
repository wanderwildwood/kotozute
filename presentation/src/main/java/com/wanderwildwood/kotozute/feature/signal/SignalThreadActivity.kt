package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.common.darkWindow
import com.wanderwildwood.kotozute.common.DarkMode
import com.wanderwildwood.kotozute.common.widget.PictureFrame
import com.wanderwildwood.kotozute.common.widget.SelectionMenu
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.wanderwildwood.kotozute.common.util.AttachmentWords
import com.wanderwildwood.kotozute.common.util.ClipboardUtils
import com.wanderwildwood.kotozute.common.util.ClosedByBlock
import com.wanderwildwood.kotozute.common.util.Whereabouts
import com.wanderwildwood.kotozute.common.util.ArmedWatch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.base.QkThemedActivity
import com.wanderwildwood.kotozute.common.util.extensions.setVisible
import com.wanderwildwood.kotozute.databinding.SignalMessageListItemBinding
import com.wanderwildwood.kotozute.databinding.SignalThreadActivityBinding
import com.wanderwildwood.kotozute.model.SignalMessage
import com.wanderwildwood.kotozute.interactor.UpdateScheduledMessageAlarms
import com.wanderwildwood.kotozute.repository.ScheduledMessageRepository
import com.wanderwildwood.kotozute.repository.IdentityNotice
import com.wanderwildwood.kotozute.repository.SafetyNumberChanged
import com.wanderwildwood.kotozute.repository.SignalRepository
import com.wanderwildwood.kotozute.common.util.DateFormatter
import com.wanderwildwood.kotozute.common.util.MessageLinks
import com.wanderwildwood.kotozute.common.util.TranslateApp
import dagger.android.AndroidInjection
import io.reactivex.disposables.CompositeDisposable
import io.realm.RealmResults
import org.json.JSONArray
import android.util.LruCache
import java.util.Calendar
import javax.inject.Inject
import kotlin.concurrent.thread
import com.wanderwildwood.kotozute.common.util.GallerySaver
import com.wanderwildwood.kotozute.model.SavedFileNames
import timber.log.Timber
import kotlin.math.abs
import java.util.concurrent.TimeUnit
import com.wanderwildwood.kotozute.common.util.extensions.dpToPx
import com.wanderwildwood.kotozute.common.util.extensions.showCursorWhenWriting
import com.wanderwildwood.kotozute.feature.compose.BubbleUtils
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.wanderwildwood.kotozute.common.util.TextViewStyler
import com.wanderwildwood.kotozute.common.util.extensions.turnsAPageOnSwipe
import com.wanderwildwood.kotozute.feature.extensions.isEmojiOnly
import com.wanderwildwood.kotozute.common.util.extensions.stopAnimatingItems
import com.wanderwildwood.kotozute.common.util.FilePicker
import com.wanderwildwood.kotozute.common.util.einkDialog

class SignalThreadActivity : QkThemedActivity() {

    @Inject lateinit var signalRepo: SignalRepository
    @Inject lateinit var dateFormatter: DateFormatter
    @Inject lateinit var textViewStyler: com.wanderwildwood.kotozute.common.util.TextViewStyler
    @Inject lateinit var notifications: SignalNotifications
    @Inject lateinit var navigator: com.wanderwildwood.kotozute.common.Navigator
    @Inject lateinit var scheduledMessageRepo: ScheduledMessageRepository
    @Inject lateinit var markTextArchived: com.wanderwildwood.kotozute.interactor.MarkArchived
    @Inject lateinit var markTextUnarchived: com.wanderwildwood.kotozute.interactor.MarkUnarchived
    @Inject lateinit var updateScheduledMessageAlarms: UpdateScheduledMessageAlarms

    private lateinit var binding: SignalThreadActivityBinding
    private val disposables = CompositeDisposable()
    private var messages: RealmResults<SignalMessage>? = null
    /** The SMS thread for the same person, when there is one. */
    private var smsThreadId: Long = 0L
    private lateinit var adapter: MessageAdapter

    /**
     * The text conversation this one is joined to, by number or by hand, if any.
     *
     * This screen shows the Signal rail and nothing else -- one screen per rail, the badge
     * between them. The two were briefly merged onto one screen; the trouble with that is
     * that it leaves the badge leading somewhere that looks the same, which is no use to
     * anybody wanting to see one rail on its own.
     */
    private var linkedConversationId: Long? = null

    private var isArchived: Boolean = false
    private var isPinned: Boolean = false
    private var isMuted: Boolean = false

    /** Only groups need these; resolved once per load rather than per drawn row. */
    private var senderNames: Map<String, String> = emptyMap()

    /** Counts the reads of [senderNames], so that only the newest one is shown. */
    private var senderNamesRead = 0

    /** Everybody who has written here as far as this screen knows; null until the messages have loaded. */
    private var sendersSeen: MutableSet<String>? = null

    /**
     * Still a message request. Nothing is written into one, so no message offers Reply:
     * upstream's `MenuState.canReplyToMessage` (`!isDisplayingMessageRequest`).
     */
    private var isRequestThread = false

    /** A group an administrator has ended: it can be read, and nothing in it sent or changed. */
    private var isEndedGroup = false

    /** Ask-mode link taps land here; the subscription in onCreate answers them. */
    private val messageLinkClicks: io.reactivex.subjects.Subject<android.net.Uri> =
        io.reactivex.subjects.PublishSubject.create()
    private val isGroup: Boolean get() = threadKey.startsWith("group:")
    private lateinit var threadKey: String

    /** The picked file, already a data URI. Held until the message is actually sent. */
    private var pendingAttachment: String? = null
        set(value) {
            field = value
            showSendOrRecord()
        }
    private var pendingName: String? = null

    private val attachRail by lazy { SignalAttachRail(this, binding.attach, binding.toolbar) }

    /**
     * Pictures and files, several at once: upstream sends up to 32 in one message, drawn as an
     * album. The first is attached as one always was; the rest ride with it.
     */
    private val picker = registerForActivityResult(
        com.wanderwildwood.kotozute.common.util.FilePicker.Contract { prefs.filePicker.get() }
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        val more = uris.drop(1).take(MAX_ALBUM - 1)
        pendingLoads += more.size
        showSendOrRecord()
        attach(uris.first())
        more.forEach { attachMore(it) }
    }

    /** Album pictures after the first, as data URIs. */
    private val pendingMore = mutableListOf<String>()

    /**
     * Pictures still being read in. Send waits for them: sent early, an album would go without
     * the ones not yet read, and nothing would say so.
     */
    private var pendingLoads = 0

    private fun photoQuality() = SignalAttachment.PhotoQuality.of(prefs.signalPhotoQuality.get())

    /** Adds one more picture to what is attached, and says how many there are. */
    private fun attachMore(uri: Uri) {
        thread(isDaemon = true) {
            val result = runCatching { SignalAttachment.dataUri(this@SignalThreadActivity, uri, photoQuality()) }
            runOnUiThread {
                pendingLoads = (pendingLoads - 1).coerceAtLeast(0)
                showSendOrRecord()
                result.onSuccess { dataUri ->
                    pendingMore += dataUri
                    binding.pending.text = resources.getQuantityString(
                        R.plurals.signal_attached_many, pendingMore.size + 1, pendingMore.size + 1
                    )
                    binding.pending.setVisible(true)
                }.onFailure {
                    Toast.makeText(
                        this,
                        if (it is SignalAttachment.TooLarge) R.string.signal_attach_too_big else R.string.signal_attach_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** A picture to be opened once by whoever it reaches. Upstream offers it for photos. */
    private val viewOncePicker = registerForActivityResult(
        com.wanderwildwood.kotozute.common.util.FilePicker.Contract { prefs.filePicker.get() }
    ) { uris: List<Uri> -> uris.firstOrNull()?.let { attach(it, viewOnce = true) } }

    /** Whether the attachment in the composer goes as view-once. */
    private var pendingViewOnce = false

    /**
     * A GIF from GIPHY, fetched here as upstream's `GiphyMp4Repository.saveToBlob` does: the MP4,
     * sent as `video/mp4` marked GIF. See [SignalGifActivity].
     */
    private val gifPicker = registerForActivityResult(SignalGifActivity.Pick()) { mp4: String? ->
        if (mp4 == null) return@registerForActivityResult
        pendingLoads++
        showSendOrRecord()
        thread(isDaemon = true) {
            val result = runCatching { com.wanderwildwood.kotozute.signalstore.Giphy.fetch(mp4) }
            runOnUiThread {
                pendingLoads = (pendingLoads - 1).coerceAtLeast(0)
                result.onSuccess { bytes ->
                    pendingAttachment = com.wanderwildwood.kotozute.signal.Gifs.mark(
                        "data:${com.wanderwildwood.kotozute.signal.Gifs.CONTENT_TYPE};base64," +
                            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    )
                    pendingViewOnce = false
                    pendingName = getString(R.string.signal_gif)
                    binding.pending.text = getString(R.string.signal_attached, pendingName)
                    binding.pending.setVisible(true)
                }.onFailure {
                    Timber.w(it, "signal gif: could not fetch the one chosen")
                    Toast.makeText(this, R.string.signal_attach_failed, Toast.LENGTH_LONG).show()
                }
                showSendOrRecord()
            }
        }
    }

    /**
     * A contact, attached as its vCard -- the same one the SMS side attaches -- which the
     * sender turns into the card Signal sends. See `ContactCards` in the data module.
     */
    // Send where I am: Whereabouts asks the person, takes one fix and hands it back.
    private val askWhereabouts = registerForActivityResult(Whereabouts.AskOnce()) { result ->
        if (result !is Whereabouts.Result.Place) {
            Whereabouts.problem(this, result)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            return@registerForActivityResult
        }
        val text = Whereabouts.message(this, result)
        val draft = binding.message.text?.toString().orEmpty()
        if (draft.isBlank() && pendingAttachment == null && editing == null) {
            // Nothing written or attached: it goes as its own message, as the person asked.
            binding.message.setText(text)
            send()
        } else {
            // Something half written is never sent on their behalf: the place goes under it,
            // and the person sends both.
            binding.message.setText(if (draft.isBlank()) text else draft.trimEnd() + "\n" + text)
            binding.message.setSelection(binding.message.text?.length ?: 0)
        }
    }

    private val contactPicker = registerForActivityResult(
        com.wanderwildwood.kotozute.common.util.ContactsApp.PickContact()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        thread(isDaemon = true) {
            // Read and checked once, here, the same as the text side does: see ContactCardFile.
            // It used to attach the provider's card address and read it at send time, and
            // where the provider gave back nothing an empty message went with no card in it.
            val card = runCatching { com.wanderwildwood.kotozute.util.ContactCardFile.make(this, uri) }.getOrNull()
            runOnUiThread {
                if (card == null) {
                    Toast.makeText(this, R.string.signal_attach_failed, Toast.LENGTH_LONG).show()
                } else {
                    // The bytes are in memory, so the file is not needed past this point.
                    pendingAttachment = card.dataUri
                    pendingViewOnce = false
                    pendingName = card.name
                    binding.pending.text = getString(R.string.signal_attached, pendingName)
                    binding.pending.setVisible(true)
                    card.file.parentFile?.deleteRecursively()
                }
            }
        }
    }

    /**
     * The attachment a "Save…" is waiting on, while the system asks where to put it.
     *
     * Held rather than passed, because `ACTION_CREATE_DOCUMENT` answers through a separate
     * callback and carries nothing of ours back. Cleared as soon as it is used or abandoned.
     */
    private var pendingSave: SavedAttachment? = null

    /** An attachment on its way out of the app: what to fetch, and what to call it. */
    private data class SavedAttachment(
        val id: String,
        val filename: String,
        val type: String,
        /** Plays in place when tapped rather than being handed to another app. */
        val gif: Boolean = false,
        /** Its sender marked it a voice note; a forward keeps it one. */
        val voice: Boolean = false
    )

    /**
     * Whether an attachment is a GIF: the flag its sender set, or a real `image/gif`.
     *
     * The flag is the one that matters. What Signal's GIF keyboard sends is an MP4 with the
     * flag set, and without the flag it is an ordinary video.
     */
    private fun isGif(entry: org.json.JSONObject, type: String): Boolean =
        entry.optBoolean("gif") || type == "image/gif"

    /**
     * Where to put a saved attachment, asked of the system rather than decided here.
     *
     * `ACTION_CREATE_DOCUMENT` needs no storage permission and lets somebody put the file
     * where the app that will open it can find it. That is the whole point of the request
     * this answers: an epub is wanted **in a reader**, not in here. It is told the file's real
     * type, so what is offered matches it. Pictures and videos skip it: see [saveAttachment].
     */
    private val saveLauncher = registerForActivityResult(
        com.wanderwildwood.kotozute.common.util.FilesCreateTypedDocument()
    ) { destination: Uri? ->
        val pending = pendingSave
        pendingSave = null
        if (destination == null || pending == null) return@registerForActivityResult
        writeAttachmentTo(pending, destination)
    }

    /**
     * Whether the microphone is open right now.
     *
     * The recorder is a process-wide singleton shared with the MMS composer, so this says
     * only whether *this* screen started it. Asking the recorder would answer for both.
     */
    private var recording = false
        set(value) {
            field = value
            showSendOrRecord()
        }

    /** When the microphone opened, for the length shown and for [MIN_RECORDING_MS]. */
    private var recordingStartedAt = 0L

    /** The microphone, asked for by the call button. A call cannot start without it. */
    private val callMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) startCall() }

    /** The other person in a one-to-one conversation, as Signal knows them. */
    private val callPeer: String? get() =
        threadKey.takeIf { it.startsWith("direct:") }?.removePrefix("direct:")
            ?.takeIf { signalRepo.calls().canCall(it) }

    /**
     * Calls them. The call service is started here, while this screen is in front, because that
     * is when Android lets it have the microphone for the rest of the call.
     */
    private fun startCall() {
        val peer = callPeer ?: return
        signalRepo.calls().call(peer)
        com.wanderwildwood.kotozute.feature.signalcall.SignalCallService.start(
            this, com.wanderwildwood.kotozute.feature.signalcall.SignalCallService.ACTION_MICROPHONE
        )
        startActivity(com.wanderwildwood.kotozute.feature.signalcall.SignalCallActivity.intent(this))
    }

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // Asked for because a tap asked for it, so act on the answer rather than making
        // somebody tap again for the same thing.
        if (granted) {
            startRecording()
        } else if (!shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO)) {
            // ⚠ Android has stopped asking: denied twice, or turned off in settings. Every
            // tap after this was the same toast and no dialog, with nothing on screen saying
            // where the switch is. Signal answers this case with a dialog that opens the
            // app's settings (`withPermanentDenialDialog`); so does this.
            einkDialog()
                .setMessage(R.string.signal_record_permission_off)
                .setPositiveButton(R.string.signal_record_permission_settings) { _, _ ->
                    navigator.showPermissions()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            Toast.makeText(this, R.string.signal_record_needs_permission, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        binding = SignalThreadActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)

        threadKey = SignalConversationsActivity.threadKeyOf(intent)
        if (threadKey.isBlank()) { finish(); return }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        // The toolbar holds its own title view so the rail badge can sit beside it, the way
        // the SMS thread holds its own. The stock one would draw over both.
        supportActionBar?.setDisplayShowTitleEnabled(false)
        val passed = SignalConversationsActivity.titleOf(intent)
        binding.toolbarTitle.text = passed.ifBlank { getString(R.string.signal_title) }
        // Always read the row: the title is only missing when arriving from the SMS side,
        // but which shelf the thread is on has to be known however it was opened, or the
        // archive action offers to archive something already archived.
        loadThreadState(needTitle = passed.isBlank())

        adapter = MessageAdapter()
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.recyclerView.layoutManager = lm
        binding.recyclerView.adapter = adapter
        // While messages are chosen, a tap anywhere on a row chooses or lets go of it, as in
        // the SMS thread -- not the picture opening, the link, the vote. Only a finished tap
        // is taken: its ACTION_UP is stolen, so the view under it is cancelled rather than
        // clicked, and a drag still turns the page.
        binding.recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var tapped = false
            private val taps = android.view.GestureDetector(this@SignalThreadActivity,
                object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
                        tapped = true
                        return true
                    }
                })

            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                if (chosen.isEmpty()) return false
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) tapped = false
                taps.onTouchEvent(e)
                if (e.actionMasked != android.view.MotionEvent.ACTION_UP || !tapped) return false
                tapped = false
                val row = rv.findChildViewUnder(e.x, e.y) ?: return false
                val record = (rv.getChildViewHolder(row) as? MessageHolder)?.current ?: return false
                toggleChosen(record)
                return true
            }
        })
        // As in an SMS thread: by pixels, so a bubble taller than the screen takes two pages
        // rather than being skipped.
        binding.recyclerView.turnsAPageOnSwipe()

        // Measurement only: see [ThreadTimings]. Durations and a count, never content.
        var openedAt = android.os.SystemClock.elapsedRealtime()
        val results = signalRepo.getMessages(threadKey)
        messages = results
        results.addChangeListener { data, _ ->
            val passStart = android.os.SystemClock.elapsedRealtime()
            adapter.submit(data)
            showPinned(data)
            if (isGroup) nameNewSenders()
            refreshIdentityNotice()
            binding.empty.setVisible(data.isEmpty())
            // A group's newest line may say it has just been ended.
            if (isGroup && !isEndedGroup && data.lastOrNull()?.update == true) loadThreadState(needTitle = false)
            if (data.isNotEmpty()) binding.recyclerView.scrollToPosition(data.size - 1)
            // Opened from a private reply's quote: to the message it answers, once.
            SignalConversationsActivity.takeMessageAt(intent).takeIf { it != 0L }?.let(::jumpTo)
            markRead(data)
            val now = android.os.SystemClock.elapsedRealtime()
            if (openedAt != 0L) {
                ThreadTimings.report(ThreadTimings.Step.OPEN, now - openedAt, data.size)
                openedAt = 0L
            } else {
                ThreadTimings.report(ThreadTimings.Step.CHANGE, now - passStart, data.size)
            }
        }
        adapter.submit(results)
        showPinned(results)
        setUpIdentityNotice()
        refreshIdentityNotice()
        binding.empty.setVisible(results.isEmpty())
        markRead(results)
        // A send settling, or a receipt coming in, redraws the row it changed as soon as the
        // write is made. See [redrawChangedStatuses].
        disposables.add(
            signalRepo.sendStatesChanged()
                .filter { it == threadKey }
                .observeOn(io.reactivex.android.schedulers.AndroidSchedulers.mainThread())
                .subscribe { redrawChangedStatuses() }
        )

        // The composer is disabled, visibly and with a reason, whenever a send would
        // fail. Sending has no offline queue: a message the user thinks they sent and
        // which never arrives is worse than being told plainly that it cannot go now.
        disposables.add(signalRepo.connectionState().subscribe { conn ->
            // Three states, not two: connected, on its way, and not going to happen. The
            // middle one used to read as the last one, on every launch.
            val blocked = when {
                conn.signalConnected -> null
                conn.connecting -> getString(R.string.signal_connecting_signal)
                else -> getString(R.string.signal_cannot_send_signal)
            }
            runOnUiThread {
                binding.cannotSend.text = blocked.orEmpty()
                binding.cannotSend.setVisible(blocked != null)
                binding.send.isEnabled = blocked == null
                binding.message.isEnabled = blocked == null
            }
        })

        // The same dialog the SMS thread shows, worded identically, because it is the same
        // question about the same kind of message.
        disposables.add(messageLinkClicks.subscribe { uri ->
            einkDialog()
                .setTitle(R.string.messageLinkHandling_dialog_title)
                .setMessage(getString(R.string.messageLinkHandling_dialog_body, uri.toString()))
                .setPositiveButton(R.string.messageLinkHandling_dialog_positive) { _, _ ->
                    // Shown to the person rather than logged: they asked for this link to
                    // open, so a phone with nothing that handles it has to say so.
                    com.wanderwildwood.kotozute.common.util.WebLinks.open(this, uri)
                }
                .setNegativeButton(R.string.messageLinkHandling_dialog_negative, null)
                .show()
        })

        binding.send.setOnClickListener { send() }
        // Hold Send to send it later. A second button would cost a sixth of the composer
        // row on a 480px screen to hold something used once a month.
        binding.send.setOnLongClickListener {
            scheduleSend()
            true
        }
        findSmsCounterpart()

        if (isGroup) {
            readSenderNames()
            // A name that comes in while the group is open: only read when somebody here is
            // still without one, as this is also emitted after every send.
            disposables.add(
                signalRepo.namesChanged()
                    .observeOn(io.reactivex.android.schedulers.AndroidSchedulers.mainThread())
                    .subscribe {
                        if (SenderNames.unnamed(incomingSenders(), senderNames).isNotEmpty()) readSenderNames()
                    }
            )
        }
        // Ask for the name now, as Signal does on opening a conversation: somebody shown as
        // "Unknown" should not stay so for hours while their profile waits its turn. In a
        // group, the senders nobody has a name for. When a name arrives the threads are
        // renamed by the repository, and this screen reads its title and senders again.
        thread(isDaemon = true) {
            if (signalRepo.refreshNamesOnOpen(threadKey) <= 0) return@thread
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (isGroup) readSenderNames()
                loadThreadState(needTitle = true)
            }
        }
        // The badge is the way across, as it has always been. The conversation is merged on
        // this screen, but the separate threads are still worth reaching -- being able to
        // see one rail on its own is the point of keeping them apart underneath.
        binding.railBadge.setOnClickListener {
            if (smsThreadId != 0L) {
                navigator.showConversation(smsThreadId)
                // Crossing rails replaces this screen rather than stacking on top of it.
                // Without this, hopping SMS -> Signal -> SMS -> Signal left four thread
                // screens on the stack and back walked all the way down through them; from a
                // conversation, back should mean the conversation list.
                finish()
            }
        }
        showRailBadge()
        binding.searchClose.setOnClickListener { closeSearch() }
        binding.searchField.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val query = s?.toString().orEmpty()
                adapter.filterBy(query)
                binding.searchCount.text = when {
                    query.isBlank() -> ""
                    adapter.matchCount() == 0 -> getString(R.string.signal_find_none)
                    else -> adapter.matchCount().toString()
                }
                // Newest match in view, which is where a conversation is usually read from.
                if (adapter.itemCount > 0) {
                    binding.recyclerView.scrollToPosition(adapter.itemCount - 1)
                }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })

        // A picture copied in an SMS chat, another Signal chat or another app, pasted here.
        // Not while a sent message is being edited: an edit changes the words only, and the
        // paste is swallowed rather than typed in as the picture's address.
        binding.message.onPasteContent = { uris ->
            if (editing == null) attachPasted(uris)
            true
        }

        // "@" at the start of a word in a group offers the members, as Signal's composer does.
        // What is chosen is written as "@Name"; the send turns that into a real mention.
        if (threadKey.startsWith("group:")) {
            binding.message.addTextChangedListener(object : android.text.TextWatcher {
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (s == null || count != 1 || before != 0) return
                    if (s[start] != '@' || (start > 0 && !s[start - 1].isWhitespace())) return
                    offerMention(start + 1)
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }

        // A picture or file, a GIF, or a contact card -- the things Signal's own attach sheet
        // offers that this rail can send.
        // And where you are, from Whereabouts, when it is installed to ask.
        binding.attach.setOnClickListener {
            // 12-09 (forum #268): pictures have their own row, asked for as pictures and videos the way an
            // SMS's gallery button asks, so Cabinet opens on the camera's folder, newest first; asking for any
            // file opened its file browser in name order, with this morning's photo at the far end.
            // Drawn as the SMS chat draws its choices (SignalAttachRail), decided the same day.
            // Top to bottom; Picture or video sits nearest the + button.
            attachRail.show(listOfNotNull(
                SignalAttachRail.Row(R.drawable.ic_place_black_24dp, R.string.whereabouts_send) {
                    askWhereabouts.launch(Unit)
                }.takeIf { Whereabouts.isAvailable(this) },
                SignalAttachRail.Row(R.drawable.ic_poll_black_24dp, R.string.signal_poll_new) { askForPoll() },
                SignalAttachRail.Row(R.drawable.ic_person_black_24dp, R.string.signal_attach_contact) {
                    contactPicker.launch(null)
                },
                SignalAttachRail.Row(R.drawable.ic_av_timer_black_24dp, R.string.signal_attach_view_once) {
                    FilePicker.askOnce(this, prefs) { viewOncePicker.launch("image/*" to false) }
                },
                SignalAttachRail.Row(R.drawable.ic_gif_black_24dp, R.string.signal_attach_gif) { gifPicker.launch(Unit) },
                SignalAttachRail.Row(R.drawable.ic_attachment_black_24dp, R.string.signal_attach_file) {
                    FilePicker.askOnce(this, prefs) { picker.launch("*/*" to true) }
                },
                SignalAttachRail.Row(R.drawable.ic_insert_photo_black_24dp, R.string.signal_attach_picture) {
                    FilePicker.askOnce(this, prefs) { picker.launch("image/*,video/*" to true) }
                },
            ))
        }

        binding.record.setOnClickListener {
            if (recording) stopRecording() else askForMicThenRecord()
        }
        // While recording, this line says so, and tapping it is the way out: it has to close the
        // microphone too. Clearing the line alone left the recorder running and this screen
        // still "recording", so the send button never came back until the thread was reopened.
        binding.pending.setOnClickListener {
            if (recording) cancelRecording() else clearAttachment()
            showSendOrRecord()
        }
        binding.replying.setOnClickListener { clearReply() }
        // Once: a rebuilt screen keeps the intent, and a reply already sent or put down is over.
        if (savedInstanceState == null) {
            SignalConversationsActivity.privateReplyOf(intent)?.let { (group, at) -> startPrivateReply(group, at) }
        }

        // ⚠ The layout hides the cursor and nothing here ever showed it again, so on this
        // rail there was never a cursor at all.
        binding.message.showCursorWhenWriting()
        offerFormatting()
        binding.message.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                showSendOrRecord()
                // Only what the reader types: a draft put back, or cleared after a send, is
                // not somebody typing.
                if (!binding.message.isFocused) return
                if (s.isNullOrEmpty()) signalRepo.stoppedComposing(threadKey)
                else signalRepo.composing(threadKey)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        showSendOrRecord()
        // Shared from another app: put in and held, for the person to send. Once, as above.
        if (savedInstanceState == null) {
            SignalConversationsActivity.sharedTextOf(intent).takeIf { it.isNotBlank() }?.let {
                binding.message.setText(it)
                binding.message.setSelection(binding.message.text?.length ?: 0)
            }
            SignalConversationsActivity.sharedFilesOf(intent).takeIf { it.isNotEmpty() }?.let(::attachPasted)
        }

        disposables.add(
            signalRepo.typing(threadKey)
                .observeOn(io.reactivex.android.schedulers.AndroidSchedulers.mainThread())
                .subscribe { names -> showTyping(names) }
        )
    }

    /** Who is typing, on the line above the composer; gone when nobody is. */
    private fun showTyping(names: List<String>) {
        binding.typing.text = when {
            names.isEmpty() -> ""
            !isGroup -> getString(R.string.signal_typing_direct)
            names.size == 1 -> getString(R.string.signal_typing_one, names[0])
            names.size == 2 -> getString(R.string.signal_typing_two, names[0], names[1])
            else -> getString(R.string.signal_typing_many)
        }
        binding.typing.setVisible(names.isNotEmpty())
    }

    /**
     * ⚠ Asked of the database, not by walking [data]. This runs on opening and on every change
     * to the thread -- a message sent, a receipt, a reaction -- and reading the date and the
     * read flag off every message in a long history took seconds each time: a thread brought
     * in from a desktop export took 4.5 s to open and as long again to show a sent message.
     */
    /**
     * Redraws each row on screen whose status line no longer says what it was drawn saying.
     *
     * ⛔ The rows are the live results, read at whatever moment this screen's copy of the
     * database stands at, and that copy moved on only when Realm's change notice for the
     * thread reached this screen. That notice is shared with every live list the app holds
     * open and arrived anywhere from at once to forty seconds after a send had settled (timed
     * on a Kompakt, 12-01: sent in 0.4 s, "Sending…" until 8.5 s; 40.8 s on the first send
     * after a while in the background). Until it came, the row went on saying "Sending…" and
     * people concluded sending was slow.
     *
     * Now the repository says when it has written a send's outcome or a receipt, and this
     * brings the copy up to that write at once. `refresh` delivers the change notice itself
     * when it had not come yet, and that redraws the list as it always has; otherwise only a
     * row that now reads differently is redrawn -- one row, not the screen.
     */
    private fun redrawChangedStatuses() {
        val results = messages ?: return
        if (isFinishing || !results.isValid) return
        // ⚠ On a thread with async queries Realm runs them synchronously inside `refresh`, and
        // calls the change listener from inside it too, so this is the whole conversation
        // queried and redrawn on the main thread. Timed, so a phone can say what it costs.
        val catchUpStart = android.os.SystemClock.elapsedRealtime()
        runCatching { io.realm.Realm.getDefaultInstance().use { if (!it.isInTransaction) it.refresh() } }
            .onFailure { Timber.w(it, "signal thread: could not catch up with a settled send") }
        ThreadTimings.report(
            ThreadTimings.Step.CATCH_UP,
            android.os.SystemClock.elapsedRealtime() - catchUpStart,
            if (results.isValid) results.size else 0
        )
        if (!results.isValid) return
        var redrawn = false
        val rv = binding.recyclerView
        for (i in 0 until rv.childCount) {
            val holder = rv.getChildViewHolder(rv.getChildAt(i)) as? MessageHolder ?: continue
            // No position: the whole list is already waiting to be drawn again.
            val position = holder.adapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: continue
            val m = adapter.itemAt(position)?.takeIf { it.isValid } ?: continue
            if (m.id != holder.boundId) continue
            if (SignalRowStatus.of(m) != holder.boundStatus) {
                adapter.notifyItemChanged(position)
                redrawn = true
            }
        }
        // A message that has just been refused is what the safety-number notice counts.
        if (redrawn) refreshIdentityNotice()
    }

    /**
     * The thread's live results, once they have loaded, to ask questions of.
     *
     * ⚠ Ask them with a query, never by walking them. Walking a `RealmResults` builds an
     * object for every message and reads it across JNI, on the main thread: in a conversation
     * of a couple of thousand messages that is thousands of objects for one answer, and the
     * answers below are asked on every change and for every reply row drawn. Reported on the
     * forum as a long conversation turning slow again. Upstream answers the same questions
     * from the database too (`MessageTable`), never from the list on screen.
     */
    private fun loadedMessages(): io.realm.RealmResults<SignalMessage>? =
        messages?.takeIf { it.isValid && it.isLoaded }

    /** The message in this thread sent at [date], as a quote or a reply names it; or null. */
    private fun messageSentAt(date: Long): SignalMessage? =
        loadedMessages()?.where()?.equalTo("date", date)?.findFirst()

    /** Our own messages here that did not go. */
    private fun failedSends(): io.realm.RealmQuery<SignalMessage>? =
        loadedMessages()?.where()
            ?.equalTo("outgoing", true)
            ?.equalTo("sendState", com.wanderwildwood.kotozute.model.SignalMessage.SEND_FAILED)

    private fun markRead(data: List<SignalMessage>) {
        val results = data as? io.realm.RealmResults<SignalMessage>
        if (results == null) {
            val newest = data.maxOfOrNull { it.date } ?: return
            if (data.any { !it.outgoing && !it.read }) signalRepo.markRead(threadKey, newest)
            return
        }
        if (!results.isValid || !results.isLoaded || results.isEmpty()) return
        val unread = results.where().equalTo("outgoing", false).equalTo("read", false).count() > 0
        if (!unread) return
        val newest = results.max("date")?.toLong() ?: return
        signalRepo.markRead(threadKey, newest)
    }

    /** Reads the picked file into a data URI; see [SignalAttachment] for why it resizes. */
    private fun attach(uri: Uri, viewOnce: Boolean = false) {
        // Send waits for it: with words already in the box they would go without the picture.
        pendingLoads++
        showSendOrRecord()
        thread(isDaemon = true) {
            val type = runCatching { contentResolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
            val result = runCatching { SignalAttachment.dataUri(this@SignalThreadActivity, uri, photoQuality()) }
            runOnUiThread {
                pendingLoads = (pendingLoads - 1).coerceAtLeast(0)
                showSendOrRecord()
                result.onSuccess { dataUri ->
                    pendingAttachment = dataUri
                    pendingViewOnce = viewOnce
                    pendingName = SignalAttachment.displayName(this@SignalThreadActivity, uri) ?: type
                    // The others of an album may have been read in before this one.
                    binding.pending.text = if (pendingMore.isEmpty()) getString(
                        if (viewOnce) R.string.signal_attached_view_once else R.string.signal_attached, pendingName
                    ) else resources.getQuantityString(
                        R.plurals.signal_attached_many, pendingMore.size + 1, pendingMore.size + 1
                    )
                    binding.pending.setVisible(true)
                }.onFailure {
                    // ⚠ Told, not swallowed, and told differently for the one cause somebody
                    // can act on: a file too large is a different instruction from a file that
                    // would not read. The composer keeps no attachment either way, so nothing
                    // is sent that the person believes was attached.
                    val msg = if (it is SignalAttachment.TooLarge) {
                        R.string.signal_attach_too_big
                    } else {
                        R.string.signal_attach_failed
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // --- attachments: getting them off this screen --------------------------------------
    //
    // Reported on the forum: pictures showed "only very small and I can't do anything with
    // them (like download them)", and a file like an epub -- sent to a Kompakt precisely
    // *because* it is a quick way to get a book onto it -- could not be got out of the app at
    // all. Both were true: an image was a capped thumbnail with no gesture on it, and anything
    // else was a line of text.
    //
    // Handed to the phone rather than solved in here. This app has no image viewer and has no
    // business growing an epub reader; the device already has both, and an attachment is
    // useful exactly when it reaches them.

    /**
     * An edited message's versions, oldest first and the one showing last, each under the
     * time it was written: upstream's edit history sheet, as text.
     */
    private fun editHistory(m: SignalMessage): String {
        if (m.revisions.isBlank()) return ""
        val earlier = runCatching { JSONArray(m.revisions) }.getOrNull() ?: return ""
        val lines = (0 until earlier.length()).mapNotNull { i ->
            earlier.optJSONObject(i)?.let { v ->
                dateFormatter.getDetailedTimestamp(v.optLong("at")) + "\n" + v.optString("body")
            }
        } + (dateFormatter.getDetailedTimestamp(if (m.revisionTs > 0) m.revisionTs else m.date) + "\n" + m.body)
        return lines.joinToString("\n\n")
    }

    /**
     * A poll, drawn as text: upstream's `PollComponent` without the bars. The header says what
     * kind it is -- or that it has ended -- then the question, then each option with how many
     * chose it, marked where this account did. Plain ASCII marks: the panel's font has no
     * glyph for the nicer ones. A tap on an option votes, until the poll ends.
     */
    private fun pollText(
        messageId: String,
        poll: com.wanderwildwood.kotozute.signalstore.Polls.Poll,
        mine: List<Int>
    ): CharSequence {
        val out = android.text.SpannableStringBuilder()
        out.append(
            getString(
                when {
                    poll.ended -> R.string.signal_poll_final
                    poll.multiple -> R.string.signal_poll_select_many
                    else -> R.string.signal_poll_select_one
                }
            )
        ).append("\n")
        val qStart = out.length
        out.append(poll.question)
        out.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), qStart, out.length, 0)
        val tally = poll.tally()
        poll.options.forEachIndexed { i, option ->
            out.append("\n")
            val start = out.length
            val mark = when {
                poll.multiple -> if (i in mine) "[x] " else "[ ] "
                else -> if (i in mine) "(x) " else "( ) "
            }
            out.append(mark).append(option).append("  ").append(
                resources.getQuantityString(R.plurals.signal_poll_votes, tally[i], tally[i])
            )
            if (!poll.ended) {
                out.setSpan(object : android.text.style.ClickableSpan() {
                    override fun onClick(widget: View) = votePoll(messageId, i)
                    override fun updateDrawState(ds: android.text.TextPaint) {}
                }, start, out.length, 0)
            }
        }
        return out
    }

    /** Upstream's "End poll?": nobody can vote once it has ended. */
    private fun confirmEndPoll(messageId: String) {
        einkDialog()
            .setTitle(R.string.signal_poll_end_title)
            .setMessage(R.string.signal_poll_end_body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.signal_poll_end) { _, _ ->
                thread(isDaemon = true) {
                    val result = runCatching { signalRepo.endPoll(messageId) }
                    runOnUiThread {
                        result.onFailure {
                            Toast.makeText(this, getString(R.string.signal_send_failed, sayFailure(it).orEmpty()), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun votePoll(messageId: String, index: Int) {
        if (isEndedGroup) return Toast.makeText(this, R.string.group_ended, Toast.LENGTH_SHORT).show()
        thread(isDaemon = true) {
            val result = runCatching { signalRepo.togglePollOption(messageId, index) }
            runOnUiThread {
                result.onFailure {
                    Toast.makeText(this, getString(R.string.signal_send_failed, sayFailure(it).orEmpty()), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Upstream's poll maker, in one dialog: a question, the options one to a line, and whether several may be chosen. */
    private fun askForPoll() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        // One line: a return goes on to the options rather than into the question.
        val question = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(this).apply {
            setHint(R.string.signal_poll_question)
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        }
        val options = com.wanderwildwood.kotozute.common.widget.StaticCaretEditText(this).apply {
            setHint(R.string.signal_poll_options)
            minLines = 3
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val multiple = android.widget.CheckBox(this).apply { setText(R.string.signal_poll_multiple) }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(question); addView(options); addView(multiple)
        }
        einkDialog()
            .setTitle(R.string.signal_poll_new)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.signal_poll_send) { _, _ ->
                val lines = options.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                val poll = com.wanderwildwood.kotozute.signalstore.Polls.create(question.text.toString(), multiple.isChecked, lines)
                if (poll == null) {
                    Toast.makeText(this, R.string.signal_poll_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                thread(isDaemon = true) {
                    val result = runCatching {
                        signalRepo.createPoll(threadKey, poll.question, poll.multiple, poll.options)
                    }
                    runOnUiThread {
                        result.onFailure {
                            Toast.makeText(this, getString(R.string.signal_send_failed, sayFailure(it).orEmpty()), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    /** Which pinned message the banner showed last; a tap moves on to the next. */
    private var pinnedIndex = 0

    /**
     * The pinned banner, as upstream's `PinnedMessagesComponent`: the newest pin and how many
     * there are. A tap goes to the message it names and moves on to the next; a long press
     * unpins it.
     */
    private fun showPinned(data: List<SignalMessage>) {
        val now = System.currentTimeMillis()
        // A query, for the reason in [markRead]: pins are a handful in a history of thousands.
        val results = data as? io.realm.RealmResults<SignalMessage>
        val pinned: List<SignalMessage> = if (results != null && results.isValid && results.isLoaded) {
            results.where().greaterThan("pinnedUntil", now).sort("pinnedAt", io.realm.Sort.DESCENDING).findAll()
        } else {
            data.filter { it.pinnedUntil > now }.sortedByDescending { it.pinnedAt }
        }
        binding.pinnedBar.setVisible(pinned.isNotEmpty())
        if (pinned.isEmpty()) return
        if (pinnedIndex >= pinned.size) pinnedIndex = 0
        val m = pinned[pinnedIndex]
        val preview = m.body.ifBlank {
            getString(AttachmentWords.wordForSignal(m.attachments) ?: R.string.signal_pinned_attachment)
        }.replace('\n', ' ')
        binding.pinnedBar.text = if (pinned.size == 1) getString(R.string.signal_pinned_one, preview)
        else getString(R.string.signal_pinned_many, pinnedIndex + 1, pinned.size, preview)
        val id = m.id
        val date = m.date
        binding.pinnedBar.setOnClickListener {
            adapter.positionOf(date).takeIf { it >= 0 }?.let { binding.recyclerView.scrollToPosition(it) }
            pinnedIndex = (pinnedIndex + 1) % pinned.size
            showPinned(data)
        }
        binding.pinnedBar.setOnLongClickListener {
            if (!isEndedGroup) changePin(id, pin = false, seconds = 0)
            true
        }
    }

    /** Upstream's "Keep pinned for…": 24 hours, 7 days, 30 days, or until unpinned. */
    private fun askPinDuration(messageId: String) {
        val choices = listOf(
            R.string.signal_pin_24_hours to 86_400,
            R.string.signal_pin_7_days to 604_800,
            R.string.signal_pin_30_days to 2_592_000,
            R.string.signal_pin_forever to 0
        )
        einkDialog()
            .setTitle(R.string.signal_pin_keep_for)
            .setItems(choices.map { getString(it.first) }.toTypedArray()) { _, which ->
                changePin(messageId, pin = true, seconds = choices[which].second)
            }
            .show()
    }

    private fun changePin(messageId: String, pin: Boolean, seconds: Int) {
        thread(isDaemon = true) {
            val result = runCatching {
                if (pin) signalRepo.pinMessage(messageId, seconds) else signalRepo.unpinMessage(messageId)
            }
            runOnUiThread {
                result.onFailure {
                    Toast.makeText(
                        this,
                        getString(if (pin) R.string.signal_pin_failed else R.string.signal_unpin_failed, sayFailure(it).orEmpty()),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** Whether a view-once message's picture is here to open: fetched, not spent. */
    private fun viewOnceReady(m: SignalMessage): Boolean {
        val entry = runCatching { JSONArray(m.attachments).optJSONObject(0) }.getOrNull() ?: return false
        return entry.optString("id").isNotBlank() && !entry.optBoolean("pending")
    }

    private fun openViewOnce(messageId: String) {
        startActivity(ViewOnceActivity.intentFor(this, messageId))
    }

    /**
     * The first attachment on this message that is actually on the phone, or null.
     *
     * ⚠ An id is the test, not the presence of an entry. Two kinds of row carry no id and
     * nothing to open: one this phone **sent** (Signal assigns an id on upload and never
     * reports it back) and one that arrived but was never fetched. Offering "save" for either
     * would be offering to write a file that does not exist.
     */
    private fun downloadableAttachment(m: SignalMessage): SavedAttachment? {
        // Never a view-once picture: open, save, share and forward all start here, and a
        // view-once picture is for the viewer, once. See [openViewOnce].
        if (m.viewOnce || m.attachments.isBlank()) return null
        val entry = runCatching { JSONArray(m.attachments) }.getOrNull()
            ?.takeIf { it.length() > 0 }?.optJSONObject(0) ?: return null
        val id = entry.optString("id")
        if (id.isBlank() || entry.optBoolean("pending")) return null
        val type = entry.optString("type")
        return SavedAttachment(
            id = id,
            filename = entry.optString("filename"),
            type = type,
            gif = isGif(entry, type),
            voice = entry.optBoolean("voice")
        )
    }

    /**
     * Puts an attachment somewhere another app can open it, and returns the shareable uri.
     *
     * The bytes live in this app's private store, which nothing else can read, so they are
     * copied into the cache directory the manifest's `FileProvider` is allowed to hand out.
     *
     * ⚠ The name is rebuilt rather than trusted. It arrives from whoever sent the message, so
     * it is theirs to choose: a name carrying a path separator would write outside the one
     * directory this is allowed to touch. See [safeFilename].
     *
     * @return null if the attachment is not on the phone, having said so.
     */
    private fun shareableUri(attachment: SavedAttachment): Uri? {
        // Streamed into the copy, never held whole: a long video read as one array could
        // take the app down on the phone's heap.
        val opened = runCatching { signalRepo.openAttachment(attachment.id) }.getOrNull() ?: return null
        // In a folder of its own, so the copy can be found again and removed: see
        // [SignalWorkingCopies], which clears it a couple of hours after it was staged.
        val file = runCatching {
            java.io.File(
                com.wanderwildwood.kotozute.util.SignalWorkingCopies.sharedDir(cacheDir),
                safeFilename(attachment)
            )
        }.getOrNull() ?: run { runCatching { opened.stream.close() }; return null }
        return runCatching {
            val copied = opened.stream.use { input -> file.outputStream().use { input.copyTo(it) } }
            if (copied <= 0L) throw java.io.IOException("the attachment is empty")
            androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.messagesText", file
            )
        }.onFailure {
            // Not left behind cut short, where another app would be handed half a file.
            runCatching { file.delete() }
            Timber.w(it, "signal attachment: could not stage a copy")
        }.getOrNull()
    }

    /**
     * Puts a picture on the clipboard, to be pasted into an SMS chat or another Signal one.
     * It is the staged copy [shareableUri] makes that is copied, never the private store.
     */
    private fun copyPicture(attachment: SavedAttachment) {
        thread(isDaemon = true) {
            val uri = shareableUri(attachment)
            if (uri == null) {
                attachmentWouldNotOpen {
                    Toast.makeText(this, R.string.signal_attachment_unavailable, Toast.LENGTH_SHORT).show()
                }
                return@thread
            }
            runOnUiThread {
                val said = if (ClipboardUtils.copyPicture(this, uri)) R.string.signal_message_copied
                else R.string.clipboard_unable_to_copy_to
                Toast.makeText(this, said, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * A pasted picture, attached as a picked one is: the first where nothing is attached
     * yet, any others riding with it as an album.
     */
    private fun attachPasted(uris: List<Uri>) {
        var rest = uris
        if (pendingAttachment == null) {
            attach(rest.first())
            rest = rest.drop(1)
        }
        rest = rest.take((MAX_ALBUM - 1 - pendingMore.size).coerceAtLeast(0))
        pendingLoads += rest.size
        showSendOrRecord()
        rest.forEach { attachMore(it) }
    }

    /** Opens an attachment in whatever app on the phone handles it. */
    private fun openAttachment(attachment: SavedAttachment) {
        // Reading the bytes and writing the copy are both disk work, so they happen here and
        // only the hand-off goes back to the main thread.
        thread(isDaemon = true) {
            val uri = shareableUri(attachment)
            if (uri == null) {
                attachmentWouldNotOpen {
                    Toast.makeText(
                        this, R.string.signal_attachment_unavailable, Toast.LENGTH_SHORT
                    ).show()
                }
                return@thread
            }
            runOnUiThread {
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, attachment.type.ifBlank { "*/*" }.lowercase())
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // ⚠ No chooser: it asks on every picture and has no "Always". See
                // Navigator.viewFile.
                runCatching { startActivity(intent) }
                    .onFailure {
                        // A Kompakt has few apps on it, so "nothing can open this" is an
                        // ordinary outcome rather than a fault -- and saying so beats a
                        // crash or a tap that does nothing.
                        Toast.makeText(
                            this, R.string.signal_attachment_no_app, Toast.LENGTH_LONG
                        ).show()
                    }
            }
        }
    }

    /**
     * Saves a copy. A picture or a video goes straight into the Gallery (see [GallerySaver]),
     * with its real type and an extension, so it is found where photos are; anything else asks
     * where to put it, then writes it there.
     *
     * View-once pictures never get here: [downloadableAttachment] offers no attachment for
     * them, so there is no Save entry to press.
     */
    private fun saveAttachment(attachment: SavedAttachment) {
        if (GallerySaver.canUse(attachment.type)) {
            saveAttachmentToGallery(attachment)
            return
        }
        pendingSave = attachment
        val type = if (SavedFileNames.isVague(attachment.type)) "*/*"
        else SavedFileNames.normalizeType(attachment.type)
        runCatching { saveLauncher.launch(safeFilename(attachment) to type) }
            .onFailure {
                pendingSave = null
                Timber.w(it, "signal attachment: no document picker")
                Toast.makeText(this, R.string.signal_attachment_no_app, Toast.LENGTH_LONG).show()
            }
    }

    /** Off the main thread; says where the copy went, or that it did not work. */
    private fun saveAttachmentToGallery(attachment: SavedAttachment) {
        val name = safeFilename(attachment)
        thread(isDaemon = true) {
            val opened = runCatching { signalRepo.openAttachment(attachment.id) }.getOrNull()
            if (opened == null) {
                attachmentWouldNotOpen {
                    Toast.makeText(this, R.string.signal_attachment_save_failed, Toast.LENGTH_LONG).show()
                }
                return@thread
            }
            val saved = opened.length > 0 && runCatching {
                opened.stream.use { GallerySaver.save(this, it, name, attachment.type) }
            }.onFailure { Timber.w(it, "signal attachment: could not save to the Gallery") }.isSuccess
            if (opened.length <= 0) runCatching { opened.stream.close() }
            runOnUiThread {
                val message = if (saved) {
                    getString(R.string.attachment_saved_to, GallerySaver.folderFor(attachment.type))
                } else {
                    getString(R.string.signal_attachment_save_failed)
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Copies the attachment into the document the person chose.
     *
     * Off the main thread, and it reports both ways: a save that quietly did not happen is
     * indistinguishable from one that did until the file is looked for and is not there.
     */
    private fun writeAttachmentTo(attachment: SavedAttachment, destination: Uri) {
        thread(isDaemon = true) {
            // Streamed into the document, never held whole; see [shareableUri].
            val opened = runCatching { signalRepo.openAttachment(attachment.id) }.getOrNull()
            if (opened == null) {
                attachmentWouldNotOpen {
                    Toast.makeText(this, R.string.signal_attachment_save_failed, Toast.LENGTH_LONG).show()
                }
                return@thread
            }
            val written = opened.length > 0 && runCatching {
                opened.stream.use { input ->
                    val copied = contentResolver.openOutputStream(destination)?.use { input.copyTo(it) }
                        ?: throw java.io.IOException("nothing would open ${'$'}destination")
                    if (copied <= 0L) throw java.io.IOException("the attachment is empty")
                }
            }.onFailure { Timber.w(it, "signal attachment: could not save") }.isSuccess
            if (opened.length <= 0) runCatching { opened.stream.close() }
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (written) R.string.signal_attachment_saved
                    else R.string.signal_attachment_save_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * A name safe to write into this app's cache, from one somebody else chose.
     *
     * ⚠ Anything that is not a plain name is replaced rather than cleaned up: the sender picks
     * this string, and a separator in it would put the file outside the single directory the
     * `FileProvider` is allowed to serve. The extension is kept where there is one, because it
     * is what a reader app matches on, and one is added from the type when there is none. The
     * rules live in [SavedFileNames], which has the tests.
     */
    private fun safeFilename(attachment: SavedAttachment): String = SavedFileNames.nameFor(
        attachment.filename, attachment.type, "signal-${attachment.id.takeLast(12)}"
    ) { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }

    // --- voice messages ------------------------------------------------------------------

    private fun askForMicThenRecord() {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) startRecording() else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    /**
     * Opens the microphone, in the format Signal's own clients record.
     *
     * ⚠ [MediaRecorderManager.Format.SIGNAL_AAC], not the MMS default. The recorder is shared
     * with the MMS composer, whose format is AMR narrowband because that is what survives a
     * carrier transcoder -- and which arrives on Signal as a file nothing offers to play.
     */
    private fun startRecording() {
        // A voice note playing would be recorded into the new one. Upstream pauses it the same
        // way (`ConversationFragment`'s `onSessionWillBegin`).
        SignalVoicePlayer.pause()
        val uri = com.wanderwildwood.kotozute.manager.MediaRecorderManager.startRecording(
            this,
            format = com.wanderwildwood.kotozute.manager.MediaRecorderManager.Format.SIGNAL_AAC
        )
        if (uri == Uri.EMPTY) {
            Toast.makeText(this, R.string.signal_record_failed, Toast.LENGTH_LONG).show()
            return
        }
        recording = true
        recordingStartedAt = System.currentTimeMillis()
        binding.pending.setText(R.string.signal_recording)
        binding.pending.setVisible(true)
    }

    /** Closes the microphone and throws the recording away; nothing goes into the composer. */
    private fun cancelRecording() {
        recording = false
        val uri = com.wanderwildwood.kotozute.manager.MediaRecorderManager.stopRecording()
        if (uri != Uri.EMPTY) com.wanderwildwood.kotozute.util.FileUtils.deleteFile(uri)
        binding.pending.setVisible(false)
    }

    /**
     * Closes the microphone and puts the recording in the composer, marked as a voice note.
     *
     * It is **not** sent here. A recording that sends itself the instant a finger lifts gives
     * nobody the chance to think better of it, and this screen already has a send button.
     */
    private fun stopRecording() {
        recording = false
        val uri = com.wanderwildwood.kotozute.manager.MediaRecorderManager.stopRecording()
        val heldFor = System.currentTimeMillis() - recordingStartedAt
        if (uri == Uri.EMPTY) {
            binding.pending.setVisible(false)
            Toast.makeText(this, R.string.signal_record_failed, Toast.LENGTH_LONG).show()
            return
        }

        // ⚠ A recording this short is usually a mis-tap, and AAC/ADTS has a further problem
        // with them: a stream stopped before the encoder has written a frame is a file of
        // zero length, which uploads and arrives as a voice note that plays nothing. Refusing
        // here costs a retap; not refusing sends silence that looks fine from this end.
        if (heldFor < MIN_RECORDING_MS) {
            com.wanderwildwood.kotozute.util.FileUtils.deleteFile(uri)
            binding.pending.setVisible(false)
            Toast.makeText(this, R.string.signal_record_too_short, Toast.LENGTH_SHORT).show()
            return
        }

        thread(isDaemon = true) {
            val result = runCatching {
                val bytes = contentResolver.openInputStream(uri).use { it!!.readBytes() }
                if (bytes.isEmpty()) throw IllegalStateException("the recording is empty")
                val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                // The marker rides inside the data URI so it cannot be separated from the
                // bytes it describes on the way to the sender. See [VoiceNotes].
                com.wanderwildwood.kotozute.signal.VoiceNotes.mark(
                    "data:${com.wanderwildwood.kotozute.signal.VoiceNotes.CONTENT_TYPE};base64,$encoded"
                )
            }
            // The cache copy has served its purpose either way; the bytes are in memory now
            // and the housekeeping sweep should not be the only thing that ever removes it.
            com.wanderwildwood.kotozute.util.FileUtils.deleteFile(uri)
            runOnUiThread {
                result.onSuccess { dataUri ->
                    pendingAttachment = dataUri
                    pendingName = getString(R.string.signal_voice_message)
                    binding.pending.text = getString(
                        R.string.signal_recorded,
                        spokenLength(heldFor)
                    )
                    binding.pending.setVisible(true)
                }.onFailure {
                    binding.pending.setVisible(false)
                    Toast.makeText(this, R.string.signal_record_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Who has written in this group, by service id, with the number each is known by. */
    private fun incomingSenders(): Map<String, String> =
        loadedMessages()?.where()?.equalTo("outgoing", false)?.distinct("senderUuid")?.findAll().orEmpty()
            .filter { it.senderUuid.isNotBlank() }
            .associate { it.senderUuid to it.senderNumber }

    /**
     * Somebody who had not written here when the group was opened. Their name was not read
     * then, so without this they stayed "Unknown" until the group was opened again. Asked for
     * as on opening, once for each person; an answer comes back through namesChanged. Those
     * there at the first load are asked for by onCreate.
     */
    private fun nameNewSenders() {
        val here = incomingSenders().keys
        val seen = sendersSeen
        if (seen == null) {
            sendersSeen = here.toMutableSet()
            readSenderNames()
            return
        }
        if (!seen.addAll(here)) return
        readSenderNames()
        thread(isDaemon = true) { signalRepo.refreshNamesOnOpen(threadKey) }
    }

    /** Reads the senders' names off the main thread and redraws when they differ. */
    private fun readSenderNames() {
        val read = ++senderNamesRead
        thread(isDaemon = true) {
            val names = runCatching { signalRepo.senderNamesFor(threadKey) }.getOrDefault(emptyMap())
            if (names.isEmpty()) return@thread
            runOnUiThread {
                if (isFinishing || isDestroyed || read != senderNamesRead || names == senderNames) return@runOnUiThread
                senderNames = names
                binding.recyclerView.adapter?.notifyDataSetChanged()
            }
        }
    }

    /**
     * Who wrote a quoted message and a line of what it said, for the quote above a reply and
     * the "Replying to" line over the composer -- one function so the two never disagree.
     */
    private fun quoteParts(original: SignalMessage): Pair<String, String> {
        // senderNames is only filled for groups -- in a one-to-one thread the name is
        // already at the top of the screen. Without this fallback the quote line named the
        // other person by a slice of their uuid.
        val who = when {
            original.outgoing -> getString(R.string.signal_quote_you)
            else -> senderNames[original.senderUuid]
                ?: threadTitle().takeIf { it.isNotBlank() }
                ?: com.wanderwildwood.kotozute.signal.SignalName.of(
                    name = "", number = original.senderNumber, serviceId = original.senderUuid
                )
        }
        val snippet = original.body.replace("\n", " ").trim().ifEmpty {
            getString(R.string.signal_quote_no_text)
        }
        return who to snippet
    }

    /**
     * Brings a message to the top of the screen, for a tap on a quote of it.
     *
     * A filtered list may not hold it, so the filter is left first -- a tap that did nothing
     * because the answer was hidden by a search would read as a broken link.
     */
    private fun jumpTo(date: Long) {
        var position = adapter.positionOf(date)
        if (position < 0 && binding.searchBar.visibility == View.VISIBLE) {
            closeSearch()
            position = adapter.positionOf(date)
        }
        if (position < 0) return
        (binding.recyclerView.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
            ?.scrollToPositionWithOffset(position, 0)
            ?: binding.recyclerView.scrollToPosition(position)
    }

    /**
     * The sent timestamp of the message the next send replies to, or 0.
     *
     * Kept until a send succeeds, not cleared as it starts, so a send refused over a changed
     * safety number and then resent still goes as the reply it was written as.
     */
    private var replyingTo = 0L

    /** The group [replyingTo] is a message in, when it is being answered privately; or blank. */
    private var replyingGroup = ""

    /** Asks first whether their Signal can show such a reply, as upstream's `handleReplyPrivately`. */
    private fun replyPrivately(to: String, name: String, sentAt: Long) {
        thread(isDaemon = true) {
            val shows = runCatching { signalRepo.showsPrivateReplies(to) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (shows) {
                    true -> startActivity(SignalConversationsActivity.privateReplyIntent(
                        this, to, name, threadKey.removePrefix("group:"), sentAt
                    ))
                    false -> einkDialog().setMessage(R.string.signal_reply_privately_not_supported).setPositiveButton(android.R.string.ok, null).show()
                    null -> einkDialog().setMessage(R.string.signal_reply_privately_unknown).setPositiveButton(android.R.string.ok, null).show()
                }
            }
        }
    }

    private fun startPrivateReply(groupId: String, sentAt: Long) {
        val original = signalRepo.getMessageAt("group:$groupId", sentAt) ?: return
        val group = signalRepo.getGroupTitle(groupId).orEmpty().ifBlank { getString(R.string.signal_quote_a_group) }
        val (who, snippet) = quoteParts(original)
        replyingTo = sentAt
        replyingGroup = groupId
        binding.replying.text = getString(R.string.signal_replying_in_group, who, group, snippet)
        binding.replying.setVisible(true)
        binding.message.requestFocus()
    }

    private fun startReply(sentAt: Long) {
        val original = messageSentAt(sentAt) ?: return
        val (who, snippet) = quoteParts(original)
        replyingTo = sentAt
        replyingGroup = ""
        binding.replying.text = getString(R.string.signal_replying, who, snippet)
        binding.replying.setVisible(true)
        binding.message.requestFocus()
    }

    private fun clearReply() {
        replyingTo = 0L
        replyingGroup = ""
        binding.replying.setVisible(false)
        if (editing != null) {
            editing = null
            binding.message.setText("")
        }
    }

    private fun offerMention(at: Int) {
        thread(isDaemon = true) {
            val names = runCatching { signalRepo.mentionableNames(threadKey) }.getOrDefault(emptyMap())
                .values.filter { it.isNotBlank() }.distinct().sorted()
            if (names.isEmpty()) return@thread
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                einkDialog()
                    .setTitle(R.string.signal_mention_pick)
                    .setItems(names.toTypedArray()) { _, which ->
                        val text = binding.message.text ?: return@setItems
                        // Where the "@" was typed, if it is still there.
                        if (at <= text.length && text.getOrNull(at - 1) == '@') {
                            val name = names[which] + " "
                            text.insert(at, name)
                            binding.message.setSelection(at + name.length)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** The id of the message the composer is editing, or null. Shares the reply's strip. */
    private var editing: String? = null

    private fun startEdit(messageId: String, body: String) {
        clearReply()
        editing = messageId
        binding.replying.text = getString(R.string.signal_editing)
        binding.replying.setVisible(true)
        binding.message.setText(body)
        binding.message.setSelection(body.length)
        binding.message.requestFocus()
    }

    private fun sendEdit(messageId: String, body: String) {
        binding.send.isEnabled = false
        thread(isDaemon = true) {
            val result = runCatching { signalRepo.edit(messageId, body) }
            runOnUiThread {
                binding.send.isEnabled = true
                result
                    .onSuccess { clearReply() }
                    .onFailure { failure ->
                        if (failure is com.wanderwildwood.kotozute.repository.SentButNotFiled) {
                            clearReply()
                        } else {
                            Toast.makeText(
                                this,
                                getString(R.string.signal_edit_failed, sayFailure(failure).orEmpty()),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
            }
        }
    }

    /**
     * Play, pause or resume a received voice note.
     *
     * The player itself is [SignalVoicePlayer], outside this screen, so a note goes on with
     * the screen locked or the thread closed -- upstream's split between
     * `VoiceNotePlaybackService` and the `VoiceNoteMediaController` a conversation holds.
     * A different note replaces the one loaded; [SignalVoicePlayer] remembers where that one
     * was.
     *
     * ⚠ Written to a cache file rather than played from memory. `MediaPlayer` takes a path,
     * a URI or a file descriptor and none of those is a byte array; the alternative is a
     * local socket, which is a lot of machinery for a file measured in tens of kilobytes.
     * [SignalVoicePlayer] deletes the copy as soon as playback ends or is replaced.
     *
     * @param onStarted called once the note is playing from cold, not on a resume.
     */
    /**
     * Says why an attachment would not open. When the reason is that attachments are locked
     * -- on the phone, encrypted, and the phone will not release their key -- it says that, in
     * a dialog that stays, with what may help. Otherwise [otherwise] says what it always did.
     *
     * From any thread: the question goes to the keystore, so it is asked off the main one.
     */
    private fun attachmentWouldNotOpen(otherwise: () -> Unit) {
        thread(isDaemon = true) {
            val locked = runCatching { signalRepo.attachmentsLocked() }.getOrDefault(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (locked) {
                    einkDialog()
                        .setMessage(R.string.signal_attachments_locked)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                } else {
                    otherwise()
                }
            }
        }
    }

    /** Said in a dialog that stays until pressed: a toast is gone before the panel has shown it. */
    private fun voiceNoteFailed() {
        if (isFinishing || isDestroyed) return
        einkDialog()
            .setMessage(R.string.signal_voice_message_failed)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun toggleVoiceNote(id: String, onStarted: () -> Unit) {
        if (SignalVoicePlayer.isCurrent(id)) {
            if (SignalVoicePlayer.isPlaying) SignalVoicePlayer.pause()
            else SignalVoicePlayer.resume(this)
            return
        }

        thread(isDaemon = true) {
            val bytes = signalRepo.loadAttachment(id)
            if (bytes == null || bytes.isEmpty()) {
                attachmentWouldNotOpen { voiceNoteFailed() }
                return@thread
            }
            // Played from memory: nothing decrypted is written anywhere to be played.
            runOnUiThread {
                val started = SignalVoicePlayer.start(this, id, bytes, threadKey, threadTitle())
                if (started) onStarted() else voiceNoteFailed()
            }
        }
    }

    /**
     * Redraw the rows showing a voice note, after the player changed. Only the voice rows,
     * and only what they show of it: a whole-row rebind would redraw the bubble too, and
     * every redraw is a panel refresh.
     */
    private val voiceListener = SignalVoicePlayer.Listener {
        redrawVoiceRows()
        scheduleVoiceTick()
    }

    private fun redrawVoiceRows(onlyPlaying: Boolean = false) {
        val list = binding.recyclerView
        val current = SignalVoicePlayer.currentId
        for (i in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(i)) as? MessageHolder ?: continue
            // A tick moves only the playing row: setText redraws even an unchanged time.
            if (onlyPlaying && holder.voiceId != current) continue
            holder.drawVoice()
        }
    }

    private val voiceTicker = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Moves the playing row's bar and time on, once a second while it plays and this screen is
     * showing. ⚠ Once a second, not upstream's 50 ms (`VoiceNoteMediaController`'s progress
     * handler): every tick is an e-ink refresh of the row. Stopped in [onPause] as upstream's is.
     */
    private val voiceTick = object : Runnable {
        override fun run() {
            redrawVoiceRows(onlyPlaying = true)
            if (SignalVoicePlayer.isPlaying) voiceTicker.postDelayed(this, VOICE_TICK_MS)
        }
    }

    private fun scheduleVoiceTick() {
        voiceTicker.removeCallbacks(voiceTick)
        if (SignalVoicePlayer.isPlaying) voiceTicker.postDelayed(voiceTick, VOICE_TICK_MS)
    }

    /** "3:10": minutes unpadded, seconds two digits, as upstream's `AudioView_duration`. */
    private fun voiceClock(ms: Int): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    /**
     * The GIF playing, the row it plays in, and whichever of the two players is playing it.
     * One at a time, like voice notes.
     *
     * ⚠ The row is remembered because a GIF plays *in* it, on its own views: a row recycled
     * onto another message mid-play would otherwise go on playing somebody else's GIF.
     * [MessageHolder.bindAttachment] stops it when that happens.
     */
    private var gifId: String? = null
    private var gifRow: SignalMessageListItemBinding? = null
    private var gifPlayer: android.media.MediaPlayer? = null
    private var gifSurface: android.view.Surface? = null
    private var gifDrawable: android.graphics.drawable.Drawable? = null

    /**
     * Plays a GIF once, in place, or stops it if it is the one playing.
     *
     * Once, not on a loop: on e-ink every frame is a panel redraw, and a GIF that loops
     * redraws the screen for as long as the conversation is open. So it sits as its first
     * frame until somebody asks, plays through, and goes back to the first frame.
     *
     * Signal's keyboard sends an MP4, which plays on [SignalMessageListItemBinding.gifPlayer]
     * with the sound off, as Signal plays them. A real `image/gif` plays as an animated
     * drawable in the picture's own place.
     */
    private fun toggleGif(attachment: SavedAttachment, row: SignalMessageListItemBinding) {
        if (gifId == attachment.id && gifRow === row) {
            stopGif()
            return
        }
        stopGif()
        val animatedImage = attachment.type == "image/gif"
        // An animated drawable needs Android 9, and a video plays over its still at the
        // still's size -- with no still drawn there is nowhere for it to go. Either way the
        // phone gets what it had before: the file, opened in another app.
        val noStill = row.image.visibility != android.view.View.VISIBLE || row.image.width == 0
        if ((animatedImage && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) ||
            (!animatedImage && noStill)
        ) {
            openAttachment(attachment)
            return
        }
        gifId = attachment.id
        gifRow = row
        row.attachment.setText(R.string.signal_gif_playing)
        row.attachment.setVisible(true)

        thread(isDaemon = true) {
            val bytes = runCatching { signalRepo.loadAttachment(attachment.id) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
            val animatable = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
            val drawable = if (bytes != null && animatedImage && animatable) decodeAnimated(bytes) else null
            runOnUiThread {
                // Stopped, or replaced by another tap, while the bytes were loading.
                if (gifId != attachment.id || gifRow !== row) return@runOnUiThread
                val started = when {
                    bytes == null -> false
                    animatedImage -> animatable && drawable != null && playDrawable(drawable, row)
                    else -> playVideo(bytes, row)
                }
                if (!started) gifFailed()
            }
        }
    }

    private fun gifFailed() {
        stopGif()
        Toast.makeText(this, R.string.signal_gif_failed, Toast.LENGTH_SHORT).show()
    }

    /** Decoded no larger than it is drawn, for the same reason as the thumbnails. */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.P)
    private fun decodeAnimated(bytes: ByteArray): android.graphics.drawable.AnimatedImageDrawable? =
        if (com.wanderwildwood.kotozute.picture.PictureLimit.tooLarge(bytes)) null else runCatching {
            android.graphics.ImageDecoder.decodeDrawable(
                android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
            ) { decoder, info, _ ->
                decoder.setTargetSampleSize(
                    SignalAttachment.sampleSizeFor(
                        info.size.width, info.size.height, SignalAttachment.THUMBNAIL_EDGE
                    )
                )
            } as? android.graphics.drawable.AnimatedImageDrawable
        }.onFailure { Timber.w(it, "signal gif: would not decode") }.getOrNull()

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.P)
    private fun playDrawable(
        drawable: android.graphics.drawable.AnimatedImageDrawable,
        row: SignalMessageListItemBinding
    ): Boolean {
        // Zero repeats: it plays through once. The default is whatever the file asks for,
        // which for nearly every GIF ever made is for ever.
        drawable.repeatCount = 0
        drawable.registerAnimationCallback(object : android.graphics.drawable.Animatable2.AnimationCallback() {
            override fun onAnimationEnd(d: android.graphics.drawable.Drawable?) {
                if (gifDrawable === drawable) stopGif()
            }
        })
        gifDrawable = drawable
        row.image.setImageDrawable(drawable)
        drawable.start()
        return true
    }

    private fun playVideo(bytes: ByteArray, row: SignalMessageListItemBinding): Boolean {
        val view = row.gifPlayer
        fun start(texture: android.graphics.SurfaceTexture): Boolean = runCatching {
            val surface = android.view.Surface(texture)
            gifSurface = surface
            gifPlayer = android.media.MediaPlayer().apply {
                setDataSource(SignalAttachment.BytesSource(bytes))
                setSurface(surface)
                // Signal plays GIFs silent, and most have no sound to play.
                setVolume(0f, 0f)
                isLooping = false
                setOnPreparedListener { it.start() }
                setOnCompletionListener { if (gifPlayer === it) stopGif() }
                setOnErrorListener { mp, _, _ ->
                    if (gifPlayer === mp) gifFailed()
                    true
                }
                prepareAsync()
            }
        }.onFailure { Timber.w(it, "signal gif: would not play") }.isSuccess

        view.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, w: Int, h: Int) {
                if (gifRow === row && gifPlayer == null && !start(texture)) gifFailed()
            }

            override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean {
                // The row left the screen while playing.
                if (gifRow === row) stopGif()
                return true
            }

            override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) = Unit
        }
        // Over the still, which stays drawn underneath until the first frame covers it, and
        // exactly its size. ⚠ Left to match_parent inside a wrap_content frame, the surface
        // measured itself to the whole width on offer and widened the frame -- and the video,
        // stretched to fit it -- well past the picture.
        view.layoutParams = view.layoutParams.apply {
            width = row.image.width
            height = row.image.height
        }
        view.setVisible(true)
        val texture = view.surfaceTexture
        return if (view.isAvailable && texture != null) start(texture) else true
    }

    private fun stopGif() {
        val row = gifRow
        val id = gifId
        gifId = null
        gifRow = null
        gifPlayer?.let { player ->
            gifPlayer = null
            // stop() throws if it never got as far as starting; release() never does.
            runCatching { player.stop() }
            player.release()
        }
        gifSurface?.release()
        gifSurface = null
        gifDrawable?.let { drawable ->
            gifDrawable = null
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P &&
                drawable is android.graphics.drawable.AnimatedImageDrawable
            ) {
                drawable.clearAnimationCallbacks()
                drawable.stop()
            }
        }
        if (row == null || id == null) return
        row.gifPlayer.setVisible(false)
        // Back to the first frame, if the row still shows this GIF.
        if (row.image.tag == id) {
            row.attachment.setText(R.string.signal_gif_play)
            imageCache.get(id)?.let { row.image.setImageBitmap(it) } ?: adapter.notifyDataSetChanged()
        }
    }

    /**
     * How long a recording ran, as m:ss.
     *
     * Its own function rather than a `DateFormatter` entry: everything there formats a point
     * in time against the reader's locale and calendar, and a duration is neither.
     */
    private fun spokenLength(millis: Long): String {
        val seconds = (millis / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60)
    }

    /**
     * Send and the microphone share one place, as in the SMS composer: Send once there is
     * something to send, the microphone otherwise. While recording the microphone stays --
     * it is the only way to stop -- even if something has been typed meanwhile.
     */
    private fun showSendOrRecord() {
        val something = !binding.message.text.isNullOrBlank() || pendingAttachment != null
        val showSend = something && !recording && pendingLoads == 0
        binding.send.visibility = if (showSend) View.VISIBLE else View.INVISIBLE
        binding.record.visibility = if (showSend) View.INVISIBLE else View.VISIBLE
    }

    private fun clearAttachment() {
        pendingAttachment = null
        pendingMore.clear()
        pendingViewOnce = false
        pendingName = null
        binding.pending.setVisible(false)
    }

    /**
     * Put what is in the box in the scheduled list instead of sending it now.
     *
     * Text only, and said so rather than silently dropping an attachment: an attachment is
     * held as a data URI, and keeping a photo's worth of base64 in the database until
     * Tuesday is not worth what it buys.
     */
    private fun scheduleSend() {
        val body = binding.message.text?.toString().orEmpty().trim()
        if (body.isEmpty()) {
            Toast.makeText(this, R.string.signal_schedule_needs_text, Toast.LENGTH_SHORT).show()
            return
        }
        if (pendingAttachment != null || pendingMore.isNotEmpty()) {
            Toast.makeText(this, R.string.signal_schedule_no_attachments, Toast.LENGTH_LONG).show()
            return
        }

        val calendar = Calendar.getInstance()
        DatePickerDialog(this, { _, year, month, day ->
            TimePickerDialog(this, { _, hour, minute ->
                calendar.set(Calendar.YEAR, year)
                calendar.set(Calendar.MONTH, month)
                calendar.set(Calendar.DAY_OF_MONTH, day)
                calendar.set(Calendar.HOUR_OF_DAY, hour)
                calendar.set(Calendar.MINUTE, minute)
                calendar.set(Calendar.SECOND, 0)
                commitSchedule(calendar.timeInMillis, body)
            }, calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE),
                android.text.format.DateFormat.is24HourFormat(this)).darkWindow().show()
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH),
            calendar.get(Calendar.DAY_OF_MONTH)).darkWindow().show()
    }

    private fun commitSchedule(at: Long, body: String) {
        if (at <= System.currentTimeMillis()) {
            Toast.makeText(this, R.string.signal_schedule_in_the_past, Toast.LENGTH_SHORT).show()
            return
        }
        thread(isDaemon = true) {
            val failure = runCatching {
                // The thread's name rides along in recipients, which Signal does not
                // otherwise use. Without it the scheduled list would have a uuid where a
                // name should be, and no way to resolve one -- the row is read long after
                // this screen is gone.
                scheduledMessageRepo.saveScheduledMessage(
                    date = at,
                    subId = -1,
                    recipients = listOf(threadTitle()),
                    sendAsGroup = false,
                    body = body,
                    attachments = emptyList(),
                    conversationId = 0,
                    signalThreadKey = threadKey
                )
                updateScheduledMessageAlarms.execute(Unit)
            }.exceptionOrNull()
            runOnUiThread {
                if (failure == null) {
                    binding.message.setText("")
                    Toast.makeText(this, R.string.signal_scheduled, Toast.LENGTH_SHORT).show()
                } else {
                    Timber.w(failure, "signal: schedule")
                    Toast.makeText(this, R.string.signal_schedule_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** The draft's styles over [body], the draft as trimmed for sending. See [ComposeStyles]. */
    private fun draftStyles(body: String): String {
        val text = binding.message.text ?: return ""
        val lead = text.length - text.trimStart().length
        return com.wanderwildwood.kotozute.signalstore.BodyStyles.encode(ComposeStyles.of(text, lead, body))
    }

    /**
     * The draft's selection menu: Signal's formatting, Define and the other apps that act on
     * text.
     *
     * The Kompakt's selection toolbar shows three items and has no overflow, so upstream's five
     * formatting items beside Copy could not be reached, and nor could anything else past the
     * third. [SelectionMenu] keeps Android's first items on the bar and gives back a ⋮ for the
     * rest; Format is one entry in it, after Android's own and before the text apps.
     */
    private fun offerFormatting() {
        SelectionMenu.fold(
            binding.message,
            getString(R.string.signal_message_share),
            listOf(SelectionMenu.Own(getString(R.string.signal_format)) { start, end -> pickFormat(start, end) }),
        )
    }

    /** The styles in Signal's order, and Clear formatting where there is some to clear. */
    private fun pickFormat(start: Int, end: Int) {
        val text = binding.message.text ?: return
        if (start >= end) return
        val styles = listOf(
            R.string.signal_format_bold to com.wanderwildwood.kotozute.signalstore.BodyStyles.Style.BOLD,
            R.string.signal_format_italic to com.wanderwildwood.kotozute.signalstore.BodyStyles.Style.ITALIC,
            R.string.signal_format_strikethrough to com.wanderwildwood.kotozute.signalstore.BodyStyles.Style.STRIKETHROUGH,
            R.string.signal_format_monospace to com.wanderwildwood.kotozute.signalstore.BodyStyles.Style.MONOSPACE,
            R.string.signal_format_spoiler to com.wanderwildwood.kotozute.signalstore.BodyStyles.Style.SPOILER
        )
        val clearable = ComposeStyles.hasStyling(text, start, end)
        val labels = styles.map { getString(it.first) } +
            listOfNotNull(getString(R.string.signal_format_clear).takeIf { clearable })
        einkDialog()
            .setTitle(R.string.signal_format)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < styles.size) ComposeStyles.toggle(text, start, end, styles[which].second, SPOILER_SHADE)
                else ComposeStyles.clear(text, start, end)
                // Upstream leaves the cursor at the end of what was styled.
                android.text.Selection.setSelection(text, end)
            }
            .show()
    }

    private fun send() {
        val body = binding.message.text?.toString().orEmpty().trim()
        val styles = draftStyles(body)
        val attachment = pendingAttachment
        val viewOnce = pendingViewOnce && attachment != null
        val album = pendingMore.toList()
        editing?.let { id ->
            if (body.isNotEmpty()) sendEdit(id, body)
            return
        }
        if (body.isEmpty() && attachment == null) return
        binding.send.isEnabled = false
        val quoteTs = replyingTo
        val quoteGroup = replyingGroup
        // The message itself tells them the typing is over.
        signalRepo.stoppedComposing(threadKey, sent = true)
        // Measurement only: the send's timing line counts from this press. See SendTimings.
        com.wanderwildwood.kotozute.signalstore.SendTimings.noteTap()
        thread(isDaemon = true) {
            // Whether the words before a view-once picture are past the composer, sent or kept
            // as not sent. Until then the picture has not been tried and stays where it is.
            var pictureTried = !viewOnce || body.isEmpty()
            val result = runCatching {
                if (viewOnce) {
                    // A view-once picture has no caption -- upstream's media sender turns
                    // captions off with view-once on -- so words typed with it go first, as
                    // a message of their own.
                    if (body.isNotEmpty()) signalRepo.send(threadKey, body, emptyList(), quoteTs, styles, quoteGroupId = quoteGroup)
                    pictureTried = true
                    signalRepo.send(threadKey, "", listOfNotNull(attachment), 0L, "", viewOnce = true)
                } else {
                    signalRepo.send(threadKey, body, listOfNotNull(attachment) + album, quoteTs, styles, quoteGroupId = quoteGroup)
                }
            }
            runOnUiThread {
                binding.send.isEnabled = true
                result
                    .onSuccess {
                        binding.message.setText("")
                        clearAttachment()
                        clearReply()
                    }
                    .onFailure { failure ->
                        // Nothing typed is lost: a message kept in the thread as not sent is
                        // cleared from the box, and any other failure leaves the text where it was.
                        if (IdentityNotice.isIdentityProblem(failure)) {
                            // Kept in the thread as "Not sent" -- see sendThroughOutbox -- so
                            // the composer is cleared rather than holding a second copy.
                            binding.message.setText("")
                            clearAttachment()
                            clearReply()
                            identityRefused = true
                            refreshIdentityNotice()
                        } else if (failure is com.wanderwildwood.kotozute.repository.NotSent) {
                            // Kept in the thread, marked not sent with the reason, where it
                            // can be sent again -- so the composer is cleared rather than
                            // holding a second copy. See sendThroughOutbox.
                            binding.message.setText("")
                            if (pictureTried) clearAttachment()
                            clearReply()
                            Toast.makeText(
                                this,
                                getString(R.string.signal_send_failed, sayFailure(failure).orEmpty()),
                                Toast.LENGTH_LONG
                            ).show()
                        } else if (failure is com.wanderwildwood.kotozute.repository.SentButNotFiled) {
                            // ⚠ Not a failed send, and the only branch here that must not read
                            // like one. The composer still holds the text, so the obvious next
                            // move is to press send again -- and it has already gone. Cleared
                            // for the same reason a successful send clears it.
                            binding.message.setText("")
                            clearAttachment()
                            clearReply()
                            Toast.makeText(
                                this,
                                getString(R.string.signal_sent_but_not_filed),
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(
                                this,
                                getString(R.string.signal_send_failed, sayFailure(failure).orEmpty()),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
            }
        }
    }

    override fun getColoredMenuItems(): List<Int> = super.getColoredMenuItems() + R.id.signalCall

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.signal_thread, menu)
        // Through the base class, as every other screen does: that is what colors the bar's
        // icons for the theme. Without it the white Reply and Delete icons sat white on white.
        return super.onCreateOptionsMenu(menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu?): Boolean {
        menu?.findItem(R.id.signalCall)?.isVisible = callPeer != null
        menu?.findItem(R.id.signalInfo)?.isVisible = true
        menu?.findItem(R.id.signalFind)?.isVisible = true
        menu?.findItem(R.id.signalPin)?.isVisible = true
        menu?.findItem(R.id.signalMute)?.isVisible = true
        menu?.findItem(R.id.signalMarkUnread)?.isVisible = true
        menu?.findItem(R.id.archiveSignal)?.isVisible = true
        menu?.let(::prepareSelectionMenu)
        menu?.findItem(R.id.archiveSignal)?.setTitle(
            if (isArchived) R.string.signal_unarchive else R.string.signal_archive
        )
        menu?.findItem(R.id.signalPin)?.setTitle(
            if (isPinned) R.string.main_menu_unpin else R.string.main_menu_pin
        )
        menu?.findItem(R.id.signalMute)?.setTitle(
            if (isMuted) R.string.signal_unmute else R.string.signal_mute
        )
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when {
        chosen.isNotEmpty() && item.itemId != android.R.id.home && onSelectionItem(item.itemId) -> true
        else -> onThreadItem(item)
    }

    private fun onThreadItem(item: MenuItem): Boolean = when (item.itemId) {
        R.id.signalCall -> {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) startCall() else callMicPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            true
        }

        R.id.signalInfo -> {
            startActivity(SignalThreadInfoActivity.intentFor(this, threadKey))
            true
        }

        R.id.signalFind -> {
            binding.searchBar.setVisible(true)
            binding.searchField.requestFocus()
            true
        }

        R.id.signalPin -> {
            isPinned = !isPinned
            signalRepo.setPinned(threadKey, isPinned)
            invalidateOptionsMenu()
            true
        }

        R.id.signalMute -> {
            isMuted = !isMuted
            signalRepo.setMuted(threadKey, isMuted)
            invalidateOptionsMenu()
            if (isMuted) {
                Toast.makeText(this, R.string.signal_muted_toast, Toast.LENGTH_SHORT).show()
            }
            true
        }

        // Leaving the thread is part of it: marked unread and then left on screen, the
        // read-on-view below would undo it before you got anywhere.
        R.id.signalMarkUnread -> {
            signalRepo.markUnread(threadKey)
            finish()
            true
        }

        R.id.archiveSignal -> {
            val nowArchived = !isArchived
            signalRepo.setArchived(threadKey, nowArchived)
            // Both halves, because the inbox shows one row for both. Archiving only the
            // Signal side took that row away and let the text conversation spring back as a
            // row of its own -- so archiving a person made them reappear.
            linkedConversationId?.takeIf { it != 0L }?.let { id ->
                if (nowArchived) markTextArchived.execute(listOf(id))
                else markTextUnarchived.execute(listOf(id))
            }
            if (nowArchived) {
                Toast.makeText(this, R.string.signal_archived_toast, Toast.LENGTH_SHORT).show()
            }
            finish()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    /** What the menu needs to know about this thread; read once, off the looper. */
    private data class ThreadState(
        val archived: Boolean,
        val pinned: Boolean,
        val muted: Boolean,
        val name: String,
        val request: Boolean = false,
        val ended: Boolean = false
    )

    private fun loadThreadState(needTitle: Boolean) {
        thread(isDaemon = true) {
            val state = runCatching {
                io.realm.Realm.getDefaultInstance().use { realm ->
                    realm.where(com.wanderwildwood.kotozute.model.SignalThread::class.java)
                        .equalTo("threadKey", threadKey)
                        .findFirst()
                        ?.let {
                            ThreadState(
                                archived = it.archived,
                                pinned = it.pinned,
                                muted = prefs.isSignalQuiet(it.threadKey, it.muted),
                                name = com.wanderwildwood.kotozute.signal.SignalName.of(
                                    name = it.title,
                                    number = it.counterpartNumber,
                                    serviceId = it.threadKey.substringAfter(":")
                                ),
                                request = it.request
                            )
                        }
                }
            }.getOrNull()?.let {
                it.copy(ended = isGroup && runCatching { signalRepo.isGroupEnded(threadKey) }.getOrDefault(false))
            } ?: return@thread

            runOnUiThread {
                isArchived = state.archived
                isPinned = state.pinned
                isMuted = state.muted
                invalidateOptionsMenu()
                if (needTitle && state.name.isNotBlank()) {
                    // Under the count while messages are chosen; it comes back when they are not.
                    if (titleUnderSelection != null) titleUnderSelection = state.name
                    else binding.toolbarTitle.text = state.name
                }
                isEndedGroup = state.ended
                binding.endedText.setVisible(state.ended)
                if (state.ended) clearReply()
                showRequest(state.request && !state.ended, state.name.ifBlank { threadTitle() })
            }
        }
    }

    /**
     * A message request's bar, in place of the composer until it is answered: upstream's
     * `MessageRequestBottomView`. Nothing can be written into a request -- replying is what
     * accepting is for -- and a group offers no Block, which this app cannot do to a group.
     */
    private fun showRequest(request: Boolean, name: String) {
        isRequestThread = request
        binding.requestBar.setVisible(request)
        binding.composer.setVisible(!request && !isEndedGroup)
        if (!request) return
        binding.requestText.text = getString(
            if (isGroup) R.string.signal_request_group else R.string.signal_request_direct, name
        )
        binding.requestBlock.setVisible(!isGroup)
        binding.requestAccept.setOnClickListener {
            answerRequest { signalRepo.acceptRequest(threadKey) }
        }
        binding.requestBlock.setOnClickListener {
            // Closes once blocked, as Block in Info does: the chat leaves the list with it.
            answerRequest(closeAfter = true) {
                signalRepo.blockRequest(threadKey)
            }
        }
        binding.requestDelete.setOnClickListener {
            einkDialog()
                .setMessage(if (isGroup) R.string.signal_request_delete_confirm_group else R.string.signal_request_delete_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.signal_request_delete) { _, _ ->
                    answerRequest(closeAfter = true) { signalRepo.deleteRequest(threadKey) }
                }
                .show()
        }
    }

    private fun answerRequest(closeAfter: Boolean = false, answer: () -> Unit) {
        binding.requestAccept.isEnabled = false
        binding.requestDelete.isEnabled = false
        binding.requestBlock.isEnabled = false
        thread(isDaemon = true) {
            val result = runCatching(answer)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                binding.requestAccept.isEnabled = true
                binding.requestDelete.isEnabled = true
                binding.requestBlock.isEnabled = true
                result.onFailure {
                    Toast.makeText(this, getString(R.string.signal_request_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
                if (result.isSuccess) {
                    if (closeAfter) finish() else loadThreadState(needTitle = false)
                }
            }
        }
    }

    /**
     * The badge always names the rail, because on a phone where one person can hold a thread
     * on each, that is worth saying. The arrow is only there when there is somewhere to go:
     * a badge that looks tappable and does nothing is worse than a plain label.
     */
    private fun showRailBadge() {
        val label = getString(R.string.signal_rail_label)
        binding.railBadge.text = if (smsThreadId != 0L) "$label $RAIL_SWITCH_ARROW" else label
        binding.railBadge.isClickable = smsThreadId != 0L
        binding.railBadge.contentDescription =
            if (smsThreadId != 0L) getString(R.string.signal_switch_to_sms) else label
    }

    /** The last send in this screen was refused for a changed safety number. */
    private var identityRefused = false
    private var identityArmed = false
    /** The accept row's way back to its plain face; the activity's [ArmedWatch] calls it. */
    private val disarmIdentity: () -> Unit = {
        identityArmed = false
        binding.identityAccept.setText(R.string.signal_identity_accept)
    }

    /**
     * Shows, or hides, the notice for a changed safety number.
     *
     * Signal puts this choice in front of the send itself; here the refused message stays in
     * the thread as "Not sent" and the notice above it carries the two ways forward. The rule
     * for when it shows is [IdentityNotice.shows].
     */
    private fun refreshIdentityNotice() {
        if (messages == null) return
        val waiting = failedSends()?.count()?.toInt() ?: 0
        val direct = threadKey.startsWith("direct:")
        if (!direct || waiting == 0) {
            binding.identityNotice.setVisible(false)
            return
        }
        thread(isDaemon = true) {
            val changed = runCatching { signalRepo.identity(threadKey).changed }.getOrDefault(false)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val show = IdentityNotice.shows(direct, changed, identityRefused, waiting)
                binding.identityNotice.setVisible(show)
                if (!show) return@runOnUiThread
                val name = threadTitle().takeIf { it.isNotBlank() && it != getString(R.string.signal_title) }
                binding.identityNoticeText.text = name
                    ?.let { getString(R.string.signal_identity_notice, it) }
                    ?: getString(R.string.signal_identity_notice_unknown)
            }
        }
    }

    private fun setUpIdentityNotice() {
        binding.identityNoticeWhat.setOnClickListener {
            binding.identityNoticeExplain.setVisible(binding.identityNoticeExplain.visibility != View.VISIBLE)
        }
        binding.identityView.setOnClickListener {
            startActivity(SignalThreadInfoActivity.intentFor(this, threadKey))
        }
        binding.identityAccept.setOnClickListener {
            if (!identityArmed) {
                identityArmed = true
                binding.identityAccept.setText(R.string.signal_identity_accept_armed)
                ArmedWatch.of(this).arm(disarmIdentity)
            } else {
                ArmedWatch.of(this).done(disarmIdentity)
                disarmIdentity()
                acceptAndRetry()
            }
        }
    }

    /**
     * Trusts the new key, then sends each waiting message once, oldest first. Nothing goes
     * before the accept; a message that still fails stays in the thread as "Not sent".
     * Accepting archives the sessions built on the old key (`SignalStore.acceptIdentity`), so
     * the retry negotiates a fresh one.
     */
    private fun acceptAndRetry() {
        val failed = failedSends()?.findAll() ?: return
        val ids = IdentityNotice.retryOrder(failed.map { it.id to it.date })
        binding.identityAccept.isEnabled = false
        thread(isDaemon = true) {
            val outcome = IdentityNotice.acceptAndRetry(
                ids,
                accept = {
                    // Already accepted from Info counts: the key is trusted either way.
                    signalRepo.acceptIdentity(threadKey) || !signalRepo.identity(threadKey).changed
                },
                retry = { signalRepo.resend(it) }
            )
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                binding.identityAccept.isEnabled = true
                if (outcome.accepted) identityRefused = false
                val message = when {
                    !outcome.accepted -> getString(R.string.signal_safety_accept_failed)
                    outcome.stillWaiting > 0 -> getString(R.string.signal_identity_still_waiting)
                    else -> null
                }
                message?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                refreshIdentityNotice()
            }
        }
    }

    /**
     * What can be done with one of our own messages that did not go: send it again, or let it
     * go. Signal offers the same two on a failed message.
     */
    /**
     * Asked first, as Signal asks: a deleted message does not come back, and it goes from the
     * account's other devices too.
     */
    private fun confirmDeleteForMe(messageIds: List<String>, unsent: Set<String> = emptySet()) {
        if (messageIds.isEmpty()) return
        val message = if (messageIds.size == 1) getString(R.string.signal_delete_for_me_confirm)
        else resources.getQuantityString(R.plurals.signal_delete_for_me_confirm_many, messageIds.size, messageIds.size)
        einkDialog()
            .setMessage(message)
            .setPositiveButton(R.string.signal_delete_for_me) { _, _ ->
                messageIds.forEach { id ->
                    if (id in unsent) signalRepo.discardUnsent(id) else signalRepo.deleteForMe(id)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sendAgain(messageId: String) {
        thread(isDaemon = true) {
            val result = runCatching { signalRepo.resend(messageId) }
            runOnUiThread {
                result.onFailure { failure ->
                    if (IdentityNotice.isIdentityProblem(failure)) {
                        identityRefused = true
                        refreshIdentityNotice()
                    } else {
                        Toast.makeText(
                            this,
                            getString(R.string.signal_send_failed, sayFailure(failure).orEmpty()),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    /** One message's words, styles and attachment, as they go on to another conversation. */
    private data class Forwardable(val body: String, val styles: String, val saved: SavedAttachment?)

    /**
     * Forwarding, where a message can be forwarded: upstream's `MultiselectForwardFragment`
     * rules. Not a view-once message, which is the point of view-once, and not one whose
     * attachment is not on this phone -- forwarding its words without its picture would be
     * forwarding something else. Its styles go with it; who wrote it and what it replied to
     * do not, as in Signal.
     */
    private fun forwardableOf(m: SignalMessage, saved: SavedAttachment?): Forwardable? {
        if (m.viewOnce) return null
        if (m.attachments.isNotBlank() && saved == null) return null
        if (m.body.isBlank() && saved == null) return null
        return Forwardable(m.body, m.styles, saved)
    }

    private fun forwardFor(m: SignalMessage, saved: SavedAttachment?): (() -> Unit)? =
        forwardableOf(m, saved)?.let { f -> { pickForwardTarget(listOf(f)) } }

    /** Asks where once, however many messages are going, and sends them oldest first. */
    private fun pickForwardTarget(items: List<Forwardable>) {
        if (items.isEmpty()) return
        thread(isDaemon = true) {
            val threads = runCatching { signalRepo.getThreadsSnapshot(archived = false) }
                .getOrDefault(emptyList())
                // Not back into the conversation it came from.
                .filter { it.threadKey != threadKey }
                .map { it.threadKey to it.title.ifBlank { getString(R.string.signal_title) } }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (threads.isEmpty()) {
                    Toast.makeText(this, R.string.signal_forward_nowhere, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                einkDialog()
                    .setTitle(R.string.signal_forward_to)
                    .setItems(threads.map { it.second }.toTypedArray()) { _, which ->
                        forwardTo(threads[which].first, threads[which].second, items)
                    }
                    .show()
            }
        }
    }

    private fun forwardTo(target: String, title: String, items: List<Forwardable>) {
        thread(isDaemon = true) {
            // One after another, stopping at the first that fails, so what arrives is a run
            // from the start of what was chosen rather than a scattering of it.
            val result = runCatching {
                items.forEach { item ->
                    // The picture goes up again as ours, from the copy on this phone.
                    val attachment = item.saved?.let { a ->
                        val bytes = signalRepo.loadAttachment(a.id)
                            ?: throw IllegalStateException(getString(R.string.signal_forward_missing))
                        val uri = "data:${a.type.ifBlank { "application/octet-stream" }};base64," +
                            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                        if (a.voice) com.wanderwildwood.kotozute.signal.VoiceNotes.mark(uri) else uri
                    }
                    signalRepo.send(target, item.body, listOfNotNull(attachment), 0L, item.styles)
                }
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                result
                    .onSuccess { Toast.makeText(this, getString(R.string.signal_forwarded, title), Toast.LENGTH_SHORT).show() }
                    .onFailure { failure ->
                        Toast.makeText(
                            this, getString(R.string.signal_send_failed, sayFailure(failure).orEmpty()), Toast.LENGTH_LONG
                        ).show()
                    }
            }
        }
    }

    /** What one entry of a message's actions is, so the selection bar can lift some onto it. */
    private enum class Act {
        REPLY, REPLY_PRIVATELY, FORWARD, END_POLL, PIN, REACT, OPEN, SAVE, COPY_PICTURE, UNREACT, COPY, SHARE, TRANSLATE,
        EDIT, HISTORY, INFO, DELETE, WITHDRAW, SEND_AGAIN
    }

    private class Entry(val act: Act, val label: String, val run: () -> Unit)

    /**
     * Everything that can be done to one message, in the order the old long-press menu had
     * it. The selection's ⋮ lists these when exactly one message is chosen; an album picture
     * held on its own still opens them as a dialog, the way the SMS thread opens a menu for a
     * held picture.
     */
    private fun messageEntries(
        body: String,
        messageId: String,
        mine: String,
        outgoing: Boolean,
        sentAt: Long,
        /** What this message carries, where it is on the phone. Null when there is nothing. */
        attachment: SavedAttachment? = null,
        /** Whether this is one of ours that can still be edited; see [SignalRepository.canEdit]. */
        canEditHere: Boolean = false,
        /** Signal's message details, already worded. Empty for none. */
        info: String = "",
        /** Sends this message on to another conversation; null where it cannot go. */
        forward: (() -> Unit)? = null,
        /** What the message said before it was edited, worded; empty for none. */
        history: String = "",
        /** Whether it is pinned now, and so offers Unpin; null where it cannot be pinned. */
        pinned: Boolean? = null,
        /** Ends the poll this message asks; null where it is not ours, or has ended. */
        endPoll: (() -> Unit)? = null,
        /** Answers it in private; null where it cannot be, see [SignalRepository.privateReplyTo]. */
        privately: (() -> Unit)? = null
    ): List<Entry> {
        val actions = mutableListOf<Entry>()
        // An ended group takes nothing more: upstream's `MenuState` offers no reply, reaction,
        // pin, edit or taking back in one. A private reply goes to the person, so it stays.
        val open = !isEndedGroup
        if (!isRequestThread && open) actions += Entry(Act.REPLY, getString(R.string.signal_reply)) { startReply(sentAt) }
        if (!isRequestThread) privately?.let { actions += Entry(Act.REPLY_PRIVATELY, getString(R.string.signal_reply_privately), it) }
        forward?.let { actions += Entry(Act.FORWARD, getString(R.string.signal_forward), it) }
        endPoll?.takeIf { open }?.let { actions += Entry(Act.END_POLL, getString(R.string.signal_poll_end), it) }
        when (pinned.takeIf { open }) {
            true -> actions += Entry(Act.PIN, getString(R.string.signal_unpin)) { changePin(messageId, pin = false, seconds = 0) }
            false -> actions += Entry(Act.PIN, getString(R.string.signal_pin)) { askPinDuration(messageId) }
            null -> Unit
        }
        if (open) actions += Entry(Act.REACT, getString(R.string.signal_react)) { askForReaction(messageId, mine) }
        // Only where there is something to act on; see [downloadableAttachment].
        attachment?.let { saved ->
            actions += Entry(Act.OPEN, getString(R.string.signal_attachment_open)) { openAttachment(saved) }
            actions += Entry(Act.SAVE, getString(R.string.signal_attachment_save)) { saveAttachment(saved) }
            // Pictures only: what an SMS chat's box, or this one's, takes as a picture. A
            // GIF here is a short film, and a voice note is not for pasting.
            if (saved.type.startsWith("image/", ignoreCase = true)) {
                actions += Entry(Act.COPY_PICTURE, getString(R.string.message_picture_copy)) { copyPicture(saved) }
            }
        }
        if (mine.isNotEmpty() && open) {
            actions += Entry(Act.UNREACT, getString(R.string.signal_reaction_remove_mine, mine)) {
                sendReaction(messageId, mine, remove = true)
            }
        }
        if (body.isNotBlank()) {
            actions += Entry(Act.COPY, getString(R.string.signal_message_copy)) { copyText(body) }
            actions += Entry(Act.SHARE, getString(R.string.signal_message_share)) { shareText(body) }
            // Translate's panel on the whole message, when Translate is on the phone.
            TranslateApp.intent(this, body)?.let { translate ->
                actions += Entry(Act.TRANSLATE, getString(R.string.message_translate)) { startActivity(translate) }
            }
        }

        if (canEditHere && open) actions += Entry(Act.EDIT, getString(R.string.signal_edit)) { startEdit(messageId, body) }
        if (history.isNotEmpty()) actions += Entry(Act.HISTORY, getString(R.string.signal_edit_history)) {
            einkDialog()
                .setTitle(R.string.signal_edit_history)
                .setMessage(history)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        if (info.isNotEmpty()) actions += Entry(Act.INFO, getString(R.string.signal_info)) {
            einkDialog().setMessage(info).setPositiveButton(android.R.string.ok, null).show()
        }
        actions += Entry(Act.DELETE, getString(R.string.signal_delete_for_me)) { confirmDeleteForMe(listOf(messageId)) }

        // Last, because it is the destructive one, and offered only on our own messages and
        // only while Signal would still accept it -- offering it on somebody else's message,
        // or on one too old to withdraw, is offering something that can only end in an
        // apology. It arms rather than going at once; see [armWithdraw].
        if (open && SignalRepository.canWithdraw(outgoing, sentAt)) {
            actions += Entry(Act.WITHDRAW, getString(R.string.signal_withdraw)) { armWithdraw(messageId) }
        }
        return actions
    }

    /** A message that did not go: send it again, copy it, or let it go. */
    private fun unsentEntries(messageId: String, body: String): List<Entry> {
        val actions = mutableListOf<Entry>()
        actions += Entry(Act.SEND_AGAIN, getString(R.string.signal_send_again)) { sendAgain(messageId) }
        if (body.isNotBlank()) actions += Entry(Act.COPY, getString(R.string.signal_message_copy)) { copyText(body) }
        actions += Entry(Act.DELETE, getString(R.string.signal_unsent_delete)) { signalRepo.discardUnsent(messageId) }
        return actions
    }

    private fun showEntries(entries: List<Entry>) {
        einkDialog()
            .setItems(entries.map { it.label }.toTypedArray()) { _, which -> entries[which].run() }
            .show()
    }

    /**
     * Take back, asked twice. A dialog of one entry that names what a second tap will do and
     * what it costs. No timer: it stays until the person chooses it, taps outside it, presses
     * Back, or leaves the screen (the screen going off included).
     */
    private fun armWithdraw(messageId: String) {
        val dialog = einkDialog()
            .setItems(arrayOf(getString(R.string.signal_withdraw_armed))) { _, _ -> withdraw(messageId) }
            .show()
        dialog.setCanceledOnTouchOutside(true)
        val leaving = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && dialog.isShowing) dialog.dismiss()
        }
        lifecycle.addObserver(leaving)
        // Choosing it, or backing out, takes the trigger with it.
        dialog.setOnDismissListener { lifecycle.removeObserver(leaving) }
    }

    private fun copyText(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Signal message", text))
        Toast.makeText(this, R.string.signal_message_copied, Toast.LENGTH_SHORT).show()
    }

    private fun shareText(text: String) {
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                },
                getString(R.string.signal_message_share)
            )
        )
    }

    // ---- choosing messages ------------------------------------------------------------

    /**
     * One chosen message, read while its row was bound: a holder is recycled onto another
     * message, and the bar would then act on whichever one had scrolled into its place.
     */
    private class Chosen(
        val id: String,
        val date: Long,
        val body: String,
        /** A call or a line saying what changed: history, so Delete for me is all it takes. */
        val historyLine: Boolean,
        /** Ours, and did not go; deleting it discards it, as its own menu always did. */
        val unsent: Boolean,
        val forwardable: Forwardable?,
        /** Its entries, built when the ⋮ opens for it alone. */
        val entries: () -> List<Entry>
    )

    /** The messages chosen, by id, in the order they were chosen. */
    private val chosen = LinkedHashMap<String, Chosen>()

    /** The thread's name while the title says how many are chosen. See [threadTitle]. */
    private var titleUnderSelection: CharSequence? = null

    /** The conversation's name, whether or not the title is showing a count just now. */
    private fun threadTitle(): String =
        (titleUnderSelection ?: binding.toolbarTitle.text)?.toString().orEmpty()

    /**
     * Hold to choose, then tap to add more -- the SMS thread's selection, which this thread
     * did not have: a long press here opened a menu for the one message under it.
     */
    private fun toggleChosen(c: Chosen) {
        if (chosen.remove(c.id) == null) chosen[c.id] = c
        selectionChanged()
    }

    private fun clearChosen() {
        if (chosen.isEmpty()) return
        chosen.clear()
        selectionChanged()
    }

    private fun selectionChanged() {
        if (chosen.isNotEmpty()) {
            if (titleUnderSelection == null) titleUnderSelection = binding.toolbarTitle.text
            binding.toolbarTitle.text = getString(R.string.compose_title_selected, chosen.size)
        } else {
            titleUnderSelection?.let { binding.toolbarTitle.text = it }
            titleUnderSelection = null
        }
        // As the SMS thread hides its crossing while messages are chosen.
        binding.railBadge.setVisible(chosen.isEmpty())
        adapter.notifyDataSetChanged()
        invalidateOptionsMenu()
    }

    /** The chosen, oldest first: the order they were said in is the order to copy them. */
    private fun chosenInOrder(): List<Chosen> = chosen.values.sortedBy { it.date }

    private fun chosenText(): String =
        chosenInOrder().map { it.body }.filter { it.isNotBlank() }.joinToString("\n\n")

    /** Copy and Share: words only, and never from a line nobody wrote. */
    private fun chosenHasText(): Boolean =
        chosen.values.none { it.historyLine } && chosen.values.any { it.body.isNotBlank() }

    private fun chosenForwardable(): Boolean =
        chosen.isNotEmpty() && chosen.values.all { it.forwardable != null && !it.unsent }

    /** What the bar does with a selection item; false when [itemId] is not one of them. */
    private fun onSelectionItem(itemId: Int): Boolean {
        val picked = chosenInOrder()
        if (picked.isEmpty()) return false
        when (itemId) {
            R.id.signalSelReply, R.id.signalSelReact -> {
                // The one message's own entry, so the bar does exactly what ⋮ did.
                val act = if (itemId == R.id.signalSelReply) Act.REPLY else Act.REACT
                val entry = picked.singleOrNull()?.entries?.invoke()?.firstOrNull { it.act == act } ?: return false
                clearChosen()
                entry.run()
            }
            R.id.signalSelCopy -> { clearChosen(); copyText(picked.map { it.body }.filter { it.isNotBlank() }.joinToString("\n\n")) }
            R.id.signalSelShare -> { val text = chosenText(); clearChosen(); shareText(text) }
            R.id.signalSelForward -> {
                val items = picked.mapNotNull { it.forwardable }
                clearChosen()
                pickForwardTarget(items)
            }
            R.id.signalSelDelete -> {
                val single = picked.singleOrNull()
                clearChosen()
                // A message that did not go is discarded, as its own menu always did; it was
                // never anyone else's, so there is nothing to ask about.
                if (single != null && single.unsent) signalRepo.discardUnsent(single.id)
                else confirmDeleteForMe(picked.map { it.id }, unsent = picked.filter { it.unsent }.map { it.id }.toSet())
            }
            else -> {
                // One of the chosen message's own entries, listed under ⋮.
                val index = itemId - SINGLE_ENTRY_BASE
                val entries = picked.singleOrNull()?.entries?.invoke() ?: return false
                val entry = overflowEntries(entries).getOrNull(index) ?: return false
                clearChosen()
                entry.run()
            }
        }
        return true
    }

    /**
     * The one message's entries that are not already on the bar as icons. Forward is not one
     * of them: for a single message it lives here, and Reply and React have its place.
     */
    private fun overflowEntries(entries: List<Entry>): List<Entry> =
        entries.filterNot { it.act in SINGLE_BAR_ACTS }

    private fun prepareSelectionMenu(menu: Menu) {
        val selecting = chosen.isNotEmpty()
        listOf(
            R.id.signalCall, R.id.signalInfo, R.id.signalFind, R.id.signalPin,
            R.id.signalMute, R.id.signalMarkUnread, R.id.archiveSignal
        ).forEach { id -> if (selecting) menu.findItem(id)?.isVisible = false }
        menu.removeGroup(SINGLE_ENTRY_GROUP)
        val single = chosen.values.singleOrNull()
        val singleEntries = single?.entries?.invoke().orEmpty()
        // One message: Reply and React lead, where its own entries offer them (see
        // signal_thread.xml), and Forward moves under ⋮ with the rest of its entries.
        menu.findItem(R.id.signalSelReply)?.isVisible = single != null && singleEntries.any { it.act == Act.REPLY }
        menu.findItem(R.id.signalSelReact)?.isVisible = single != null && singleEntries.any { it.act == Act.REACT }
        menu.findItem(R.id.signalSelCopy)?.isVisible = selecting && chosenHasText()
        menu.findItem(R.id.signalSelForward)?.isVisible = selecting && single == null && chosenForwardable()
        menu.findItem(R.id.signalSelDelete)?.isVisible = selecting
        // Share is one of the single message's own entries; for several it stands alone.
        menu.findItem(R.id.signalSelShare)?.isVisible = selecting && single == null && chosenHasText()
        if (single != null) {
            overflowEntries(singleEntries).forEachIndexed { i, entry ->
                menu.add(SINGLE_ENTRY_GROUP, SINGLE_ENTRY_BASE + i, SINGLE_ENTRY_ORDER + i, entry.label)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            }
        }
    }

    /** The short row of emoji Signal itself offers, and a way to take one back. */
    private fun askForReaction(messageId: String, mine: String) {
        val choices = listOf("\u2764\ufe0f", "\uD83D\uDC4D", "\uD83D\uDC4E", "\uD83D\uDE02", "\uD83D\uDE2E", "\uD83D\uDE22")
        com.wanderwildwood.kotozute.common.widget.ReactionPicker.show(this, choices, mine) { emoji, remove ->
            sendReaction(messageId, emoji, remove)
        }
    }

    /**
     * Takes a message back, having been asked twice.
     *
     * Signal asks once and remembers the answer for ever. This asks every time: the gesture
     * sits one long-press from "Copy text" on a 480px screen, it cannot be undone, and it
     * reaches other people's phones.
     */
    private fun withdraw(messageId: String) {
        thread(isDaemon = true) {
            val failure = runCatching { signalRepo.withdraw(messageId) }.exceptionOrNull()
            if (failure != null) {
                Timber.w(failure, "signal: withdrawal")
                runOnUiThread {
                    Toast.makeText(
                        this, getString(R.string.signal_withdraw_failed), Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun sendReaction(messageId: String, emoji: String, remove: Boolean) {
        thread(isDaemon = true) {
            val failure = runCatching { signalRepo.react(messageId, emoji, remove) }
                .exceptionOrNull()
            if (failure != null) {
                Timber.w(failure, "signal: reaction")
                runOnUiThread {
                    Toast.makeText(
                        this, getString(R.string.signal_reaction_failed), Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /**
     * Which emoji this account already put on a message, so "remove" knows what to take off
     * -- Signal removes a specific reaction, not whatever happens to be there.
     *
     * Ours is recorded against "me" when the echo of it comes back, so this needs neither a
     * network call nor a copy of the account's own uuid.
     */
    private fun myReaction(m: SignalMessage): String = runCatching {
        val arr = JSONArray(m.reactions.ifBlank { "[]" })
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optString("who") == "me") return@runCatching e.optString("emoji")
        }
        ""
    }.getOrDefault("")

    /**
     * Who gave each reaction on a message, by name; see [ReactionDetails].
     *
     * Names as Desktop Sync's `reactorName` gives them: in a group the whole membership, not
     * only those who have written, since someone can react without ever speaking.
     */
    private fun showReactors(messageId: String, reactions: String) {
        val title = threadTitle()
        thread(isDaemon = true) {
            val members = if (isGroup) {
                runCatching { signalRepo.mentionableNames(threadKey) }.getOrDefault(emptyMap()) + senderNames
            } else {
                emptyMap()
            }
            val rows = runCatching { JSONArray(reactions) }.getOrNull()?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val e = arr.optJSONObject(i) ?: return@mapNotNull null
                    val emoji = e.optString("emoji").ifEmpty { return@mapNotNull null }
                    val who = e.optString("who")
                    val name = when {
                        who == "me" -> getString(R.string.signal_you)
                        // One to one: whoever is not this account is the person the thread is with.
                        !isGroup -> title.ifBlank { com.wanderwildwood.kotozute.signal.SignalName.unknown }
                        // A uuid means nothing to a reader; a number at least can be recognised.
                        else -> members[who] ?: if ('-' in who) getString(R.string.signal_reaction_someone) else who
                    }
                    com.wanderwildwood.kotozute.common.widget.ReactionDetails.Row(emoji, name, who == "me")
                }
            }.orEmpty()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                com.wanderwildwood.kotozute.common.widget.ReactionDetails.show(this, rows) { emoji ->
                    sendReaction(messageId, emoji, remove = true)
                }
            }
        }
    }

    private fun findSmsCounterpart() {
        thread(isDaemon = true) {
            // A link made by hand wins over any matching, and is checked first. It exists
            // for the pairs matching cannot see -- a contact whose Signal shares no number
            // at all -- and a link set from the browser has to hold here too, or the same
            // two conversations are joined in one place and separate in the other.
            runCatching { signalRepo.linkedConversationId(threadKey) }.getOrNull()?.let { linked ->
                runOnUiThread {
                    smsThreadId = linked
                    showRailBadge()
                    invalidateOptionsMenu()
                    linkedConversationId = linked
                }
                return@thread
            }

            // Otherwise the number: the thread's own, else the one the account's contact list
            // knows for this person, else -- for Note to Self -- this account's.
            val n = runCatching { signalRepo.smsNumberFor(threadKey) }.getOrNull().orEmpty()
            if (n.isBlank()) return@thread
            // This number, and only this number.
            //
            // It used to try every number on the same address-book card, so that someone
            // whose Signal was still on an old number crossed to their live SMS thread.
            // That is gone on purpose, and the same change is made on the other side in
            // findThreadForNumber: two rails reached on two different numbers are two
            // conversations, because keeping them apart is a thing a person may want and
            // the app cannot tell that intent from an oversight.
            val id = runCatching {
                conversationRepo.getConversation(listOf(n))?.id ?: 0L
            }.getOrDefault(0L)
            if (id != 0L) runOnUiThread {
                smsThreadId = id
                showRailBadge()
                invalidateOptionsMenu()
                linkedConversationId = id
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Blocked from Info, opened over this: leave for the list, where the chat has gone.
        if (ClosedByBlock.take(threadKey)) {
            finish()
            return
        }
        visibleThreadKey = threadKey
        // The key may have been accepted from Info meanwhile.
        refreshIdentityNotice()
        // Whatever was announced about this conversation is answered by reading it.
        notifications.cancel(threadKey)
        // The note may have been paused, moved or finished from the notification meanwhile.
        SignalVoicePlayer.speed = prefs.voiceSpeedTenths.get() / 10f
        SignalVoicePlayer.addListener(voiceListener)
        redrawVoiceRows()
        scheduleVoiceTick()
    }

    override fun onPause() {
        attachRail.dismiss()
        if (visibleThreadKey == threadKey) visibleThreadKey = null
        signalRepo.stoppedComposing(threadKey)
        // ⚠ The microphone does not close itself. The recorder is a process-wide singleton,
        // so a screen left while recording would hold the mic open behind whatever comes
        // next -- including the MMS composer, which would then find it already in use. The
        // recording is kept rather than discarded: it is in the composer, where an unsent
        // draft belongs.
        if (recording) stopRecording()
        // ⚠ A voice note is *not* stopped here any more: playing on with the screen locked is
        // the point of [VoiceNotePlaybackService]. Only the row's ticking stops, as upstream's
        // progress handler does in `VoiceNoteMediaController.onPause`.
        SignalVoicePlayer.removeListener(voiceListener)
        voiceTicker.removeCallbacks(voiceTick)
        stopGif()
        super.onPause()
    }

    /** Leave the filtered view before leaving the screen, so back does the nearer thing. */
    private fun closeSearch() {
        binding.searchField.setText("")
        binding.searchBar.setVisible(false)
        binding.searchCount.text = ""
        adapter.filterBy("")
    }

    override fun onBackPressed() {
        if (attachRail.isShowing) {
            attachRail.dismiss()
            return
        }
        if (chosen.isNotEmpty()) {
            clearChosen()
            return
        }
        if (binding.searchBar.visibility == android.view.View.VISIBLE) {
            closeSearch()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (chosen.isNotEmpty()) {
            clearChosen()
            return true
        }
        if (binding.searchBar.visibility == android.view.View.VISIBLE) {
            closeSearch()
            return true
        }
        finish()
        return true
    }

    override fun onDestroy() {
        messages?.removeAllChangeListeners()
        disposables.clear()
        // No stopPlayback: a voice note outlives the thread it was started from, as upstream's.
        stopGif()
        super.onDestroy()
    }

    companion object {
        /** Plain ASCII on purpose: the Kompakt's font has no glyph for the nicer arrows. */
        private const val RAIL_SWITCH_ARROW = ">"

        /** How often a playing voice note's row moves on. Each move is an e-ink refresh. */
        private const val VOICE_TICK_MS = 1000L

        /** Upstream's most attachments in one message (`RemoteConfig.maxAttachmentCount`). */
        private const val MAX_ALBUM = 32

        /** A spoiler in the draft: shown, on a light grey, so the writer can see what it hides. */
        private const val SPOILER_SHADE = 0xFFD0D0D0.toInt()

        /** The chosen message's own entries, added under ⋮ by [prepareSelectionMenu]. */
        /** What the bar shows as icons for one chosen message, and so leaves out of ⋮. */
        private val SINGLE_BAR_ACTS = setOf(Act.REPLY, Act.REACT, Act.COPY, Act.DELETE)
        private const val SINGLE_ENTRY_GROUP = 0x51
        private const val SINGLE_ENTRY_BASE = 0x5100
        private const val SINGLE_ENTRY_ORDER = 1000

        /**
         * The shortest recording worth sending.
         *
         * Below this a tap-to-start immediately followed by tap-to-stop has usually not let
         * the AAC encoder write a single frame, and what comes out is a zero-length file that
         * uploads happily and plays nothing on the other end.
         */
        private const val MIN_RECORDING_MS = 700L


        /**
         * Which conversation is on screen, so a notification is not raised about a message
         * the user is watching arrive.
         */
        @Volatile private var visibleThreadKey: String? = null

        fun isVisible(threadKey: String): Boolean = visibleThreadKey == threadKey
    }

    private inner class MessageAdapter : RecyclerView.Adapter<MessageHolder>() {
        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
            super.onAttachedToRecyclerView(recyclerView)
            recyclerView.stopAnimatingItems()
        }

        /** Everything in the thread. [items] is what is on screen, which may be a subset. */
        private var all: List<SignalMessage> = emptyList()
        private var items: List<SignalMessage> = emptyList()
        private var filter: String = ""

        // The live results themselves, not a copy: copying read every message in the thread on
        // each change, and rows are only ever read a screen at a time. See [markRead].
        fun submit(data: List<SignalMessage>) {
            all = data
            // A chosen message that has gone -- deleted here or from another device -- is no
            // longer chosen. Only read when something is, so an ordinary change still reads a
            // screen of rows and not the whole thread.
            if (chosen.isNotEmpty()) {
                val present = data.mapTo(HashSet()) { it.id }
                if (chosen.keys.retainAll(present)) selectionChanged()
            }
            applyFilter()
        }

        /** Narrow to the messages containing [query]; empty restores the whole thread. */
        fun filterBy(query: String) {
            filter = query.trim()
            applyFilter()
        }

        fun matchCount(): Int = if (filter.isEmpty()) 0 else items.size

        /** The message drawn at [position], or null when there is none. */
        fun itemAt(position: Int): SignalMessage? = items.getOrNull(position)

        /** Where the message sent at [date] is on screen, or -1 when it is not. */
        fun positionOf(date: Long): Int = items.indexOfFirst { it.date == date }

        private fun applyFilter() {
            items = if (filter.isEmpty()) all
            else all.filter { it.body.contains(filter, ignoreCase = true) }
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            MessageHolder(
                SignalMessageListItemBinding.inflate(
                    LayoutInflater.from(parent.context), parent, false
                )
            )

        override fun getItemCount() = items.size
        override fun onBindViewHolder(holder: MessageHolder, position: Int) =
            holder.bind(
                items[position],
                items.getOrNull(position - 1),
                items.getOrNull(position + 1)
            )
    }

    /**
     * Two messages belong to the same run when the same person sent them close together --
     * the SMS thread's rule, and the same ten minutes, so a conversation that crosses the
     * rails groups the same way on both sides.
     */
    private fun canGroup(m: SignalMessage, other: SignalMessage?): Boolean {
        if (other == null) return false
        // A line saying what changed stands alone; a bubble beside it is not part of a run with it.
        if (m.update || other.update) return false
        if (m.outgoing != other.outgoing) return false
        if (m.senderUuid != other.senderUuid) return false
        return TimeUnit.MILLISECONDS.toMinutes(abs(m.date - other.date)) <
            BubbleUtils.TIMESTAMP_THRESHOLD
    }

    /** Messages whose spoilers have been tapped open, while this conversation is open. */
    private val revealedSpoilers = mutableSetOf<String>()

    private inner class MessageHolder(
        private val b: SignalMessageListItemBinding
    ) : RecyclerView.ViewHolder(b.root) {
        /** The message this holder is showing, as the selection would take it. */
        var current: Chosen? = null

        /** The message this holder last drew, and what its status line said. See [redrawChangedStatuses]. */
        var boundId: String? = null
        var boundStatus: SignalRowStatus? = null

        init {
            // Corners as round as the frame's: a playing GIF lies over the still.
            b.gifPlayer.outlineProvider = PictureFrame.corners
            b.gifPlayer.clipToOutline = true
            // Pictures and the playing GIF/video keep their colours in dark mode.
            DarkMode.keep(b.image)
            DarkMode.keep(b.gifPlayer)
        }

        fun bind(m: SignalMessage, previous: SignalMessage?, next: SignalMessage?) {
            // A view-once message has no body and no attachment on purpose -- the picture
            // is gone, which is the whole promise. The row is kept so the thread does not
            // have a silent hole in it; drawn as an empty bubble it was the hole anyway, and
            // indistinguishable from a rendering fault.
            // ⚠ Decided once, as a flag. This compared `text === m.body`, and a live Realm row
            // hands back a new String on every read, so the comparison was never true and no
            // message was ever styled -- the spoilers it was there to hide were shown.
            // A view-once message is a line saying where it stands, never its picture: sent,
            // still to open, on its way, or already seen. Upstream's `RevealableMessageView`.
            val isViewOnceLine = m.viewOnce
            val viewOnceOpenable = isViewOnceLine && !m.outgoing && viewOnceReady(m)
            val text = when {
                !isViewOnceLine -> m.body
                m.outgoing -> getString(R.string.signal_view_once_sent)
                viewOnceOpenable -> getString(R.string.signal_view_once_open)
                m.attachments.isNotBlank() -> getString(R.string.signal_view_once_downloading)
                else -> getString(R.string.signal_view_once_received)
            }
            // A contact card opens from its words as well as from the attachment line under
            // them: "(contact) Ada" is the part that looks like the thing, and a tap on it
            // used to do nothing at all.
            val card = if (isViewOnceLine) null else downloadableAttachment(m)?.takeIf { it.type.contains("vcard", ignoreCase = true) }
            if (viewOnceOpenable) {
                b.body.setOnClickListener { openViewOnce(m.id) }
            } else if (card != null) {
                b.body.setOnClickListener { openAttachment(card) }
            } else {
                b.body.setOnClickListener(null)
                b.body.isClickable = false
            }
            // Links, on the same terms as the SMS thread: blocked, asked about, or opened,
            // whichever the one preference says. A Signal message is likelier than a text to
            // carry a link worth following, and until now it was something to retype.
            // Bold, italic, strikethrough, monospace, and spoilers hidden until tapped. See
            // [MessageStyles]. Only on the message's own text, never on the view-once line.
            val poll = if (isViewOnceLine) null else com.wanderwildwood.kotozute.signalstore.Polls.decode(m.poll)
            val styled = if (poll != null) {
                pollText(m.id, poll, signalRepo.pollChosenByMe(m.poll))
            } else if (!isViewOnceLine) {
                MessageStyles.apply(text, m.styles, b.body.currentTextColor, m.id in revealedSpoilers) {
                    revealedSpoilers += m.id
                    adapterPosition.takeIf { it != RecyclerView.NO_POSITION }
                        ?.let { adapter.notifyItemChanged(it) }
                }
            } else {
                text
            }
            b.body.text = MessageLinks.apply(b.body, styled, prefs, messageLinkClicks)
            // A spoiler is opened with a tap, which needs the text to take taps even when
            // links are switched off.
            if ((MessageStyles.hasSpoiler(m.styles) && m.id !in revealedSpoilers) || (poll != null && !poll.ended)) {
                b.body.movementMethod = android.text.method.LinkMovementMethod.getInstance()
            }
            b.body.setVisible(text.isNotEmpty())

            // Emoji on their own are drawn large and without a bubble on the SMS side. This
            // thread hardcoded emojiOnly = false, so the same message arriving over Signal
            // came out as small glyphs in a box. Same rule, same look, either rail.
            val emojiOnly = text.isEmojiOnly()
            textViewStyler.setTextSize(
                b.body,
                if (emojiOnly) TextViewStyler.SIZE_EMOJI else TextViewStyler.SIZE_PRIMARY
            )
            bindQuote(m)
            bindReactions(m)

            b.timestamp.text = dateFormatter.getMessageTimestamp(m.date)
            // One timestamp above a run, not one per line. Anything less than the grouping
            // threshold since the last message is the same moment as far as reading goes.
            b.timestamp.setVisible(
                TimeUnit.MILLISECONDS.toMinutes(m.date - (previous?.date ?: 0L)) >=
                    BubbleUtils.TIMESTAMP_THRESHOLD
            )
            // Who sent it only needs saying in a group. In a one-to-one thread the
            // title already says, and labelling every incoming line with the same phone
            // number is noise on a small screen.
            val label = when {
                !isGroup -> ""
                m.outgoing -> getString(R.string.signal_you)
                else -> senderNames[m.senderUuid]
                    ?: com.wanderwildwood.kotozute.signal.SignalName.of(
                        name = "", number = m.senderNumber, serviceId = m.senderUuid
                    )
            }
            b.sender.text = label
            b.sender.setVisible(label.isNotEmpty())

            // Which side a message sits on is what tells the two apart once the labels
            // are gone. Without this, dropping the "You:" prefix left a one-to-one
            // thread where both halves of the conversation look identical.
            // Delivery, on our own messages only: a receipt is something other people send
            // about ours. Nothing is shown until something is known -- an empty state would
            // otherwise read as "not delivered", which is a different and alarming claim.
            //
            // A message still on its way, or one that did not go, says so instead -- and the
            // one that did not go is where sending it again is offered, as Signal offers it on
            // the failed message itself.
            val sendState = if (m.outgoing) m.sendState else com.wanderwildwood.kotozute.model.SignalMessage.SEND_SENT
            boundId = m.id
            boundStatus = SignalRowStatus.of(m)
            b.status.setOnClickListener(null)
            b.status.isClickable = false
            when (sendState) {
                com.wanderwildwood.kotozute.model.SignalMessage.SEND_SENDING -> {
                    b.status.setVisible(true)
                    b.status.setText(R.string.signal_message_sending)
                }
                com.wanderwildwood.kotozute.model.SignalMessage.SEND_FAILED -> {
                    b.status.setVisible(true)
                    // Why, where the send said: on a phone with no working account this is the
                    // only lasting place that says so. A reason this build cannot read is left
                    // out rather than guessed.
                    val reason = com.wanderwildwood.kotozute.repository.SendFailureCodec.decode(m.sendFailure)
                    val why = reason?.let { say(SignalWording.send(it)) }
                    if (why.isNullOrBlank()) {
                        b.status.setText(R.string.signal_message_not_sent)
                    } else {
                        b.status.text = getString(R.string.signal_message_not_sent_because, why)
                    }
                    val unsentId = m.id
                    // Signal wants this phone, the account's own, to prove it is a person: the
                    // tap opens the captcha, and answering it sends this message again.
                    val challenge = (reason as? com.wanderwildwood.kotozute.repository.SendFailure.ProofRequired)?.challenge
                    if (challenge != null) {
                        b.status.setOnClickListener {
                            startActivity(SignalRegisterActivity.proofIntent(this@SignalThreadActivity, challenge))
                        }
                    } else {
                        b.status.setOnClickListener { sendAgain(unsentId) }
                    }
                }
                else -> {
                    // "Edited" as Signal marks it, on either side: somebody reading a changed
                    // message should know it changed.
                    val receipt = when {
                        !m.outgoing -> null
                        // Opened, for a view-once picture; played, for a voice message.
                        m.viewedAt > 0 && m.viewOnce -> getString(R.string.signal_message_viewed)
                        m.viewedAt > 0 && isVoiceNoteMessage(m) -> getString(R.string.signal_message_played)
                        m.readAt > 0 -> getString(R.string.signal_message_read)
                        m.deliveredAt > 0 -> getString(R.string.signal_message_delivered)
                        else -> null
                    }
                    val edited = if (m.revisionTs > 0) getString(R.string.signal_message_edited) else null
                    val byItself = if (m.outgoing && com.wanderwildwood.kotozute.moving.MovingReply.wasSentByItself(
                            prefs.movingReplySent.get(), m.threadKey, m.date
                        )
                    ) getString(R.string.moving_reply_sent_by_itself) else null
                    val line = listOfNotNull(edited, byItself, receipt).joinToString(" · ")
                    b.status.setVisible(line.isNotEmpty())
                    b.status.text = line
                }
            }

            val side = if (m.outgoing) Gravity.END else Gravity.START
            (b.root as? android.widget.LinearLayout)?.let { root ->
                // The timestamp stays centred whichever side the message is on, so only the
                // children below it follow the sender.
                listOf(b.sender, b.imageFrame, b.album, b.attachment, b.voiceNote, b.quote, b.body, b.reactions, b.status).forEach { child ->
                    (child.layoutParams as? android.widget.LinearLayout.LayoutParams)
                        ?.let { lp -> lp.gravity = side; child.layoutParams = lp }
                }
                root.gravity = Gravity.START
            }
            b.body.textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
            // ⚠ The quote sits outside the bubble, on its side -- but a quote long enough to
            // wrap fills the width, and start-aligned text then hugged the left edge above a
            // reply of ours on the right, reading as though it belonged to the other person.
            b.quote.textAlignment = if (m.outgoing) {
                android.view.View.TEXT_ALIGNMENT_VIEW_END
            } else {
                android.view.View.TEXT_ALIGNMENT_VIEW_START
            }

            // The outlined bubble, and the same first/middle/last/only shapes the SMS thread
            // uses, so a run of messages draws as one form rather than a stack of pills.
            b.body.setBackgroundResource(
                BubbleUtils.getBubble(
                    emojiOnly = emojiOnly,
                    canGroupWithPrevious = canGroup(m, previous),
                    canGroupWithNext = canGroup(m, next),
                    isMe = m.outgoing
                )
            )
            // A gap after the last message of a run, none inside one -- the grouping is the
            // bubble shape plus this, exactly as on the SMS side.
            b.root.setPadding(
                b.root.paddingLeft,
                b.root.paddingTop,
                b.root.paddingRight,
                if (canGroup(m, next)) 0 else 16.dpToPx(this@SignalThreadActivity)
            )

            // Hold to choose it, as in the SMS thread; the bar and ⋮ then act on what is
            // chosen. See [toggleChosen].
            //
            // Everything the bar needs is read now rather than off the holder later: a
            // holder is recycled onto another message, and the bar would then act on
            // whichever one had scrolled into its place.
            val messageId = m.id
            val mine = myReaction(m)
            val outgoing = m.outgoing
            val sentAt = m.date
            val saved = downloadableAttachment(m)
            val unsent = sendState != com.wanderwildwood.kotozute.model.SignalMessage.SEND_SENT
            val editable = SignalRepository.canEdit(
                m.outgoing, m.date, m.viewOnce, m.attachments.isNotBlank(), m.sendState
            ) && m.body.isNotBlank()
            // Upstream's Info: when it went, and for our own, when it arrived and was read.
            val details = listOfNotNull(
                getString(if (m.outgoing) R.string.signal_info_sent else R.string.signal_info_received,
                    dateFormatter.getDetailedTimestamp(m.date)),
                m.deliveredAt.takeIf { m.outgoing && it > 0 }?.let {
                    getString(R.string.signal_info_delivered, dateFormatter.getDetailedTimestamp(it))
                },
                m.readAt.takeIf { m.outgoing && it > 0 }?.let {
                    getString(R.string.signal_info_read, dateFormatter.getDetailedTimestamp(it))
                },
                m.revisionTs.takeIf { it > 0 }?.let {
                    getString(R.string.signal_info_edited, dateFormatter.getDetailedTimestamp(it))
                }
            ).joinToString("\n")
            val body = m.body
            // A call is a line in the history, not a message: nobody sent it, so there is
            // nothing to reply to, react to or take back.
            // A line saying what changed in the conversation is the same: history, not words.
            val callLine = messageId.startsWith("call:") || messageId.startsWith("groupcall:") || m.update
            val history = if (callLine) "" else editHistory(m)
            val pinnedNow = if (m.viewOnce) null else m.pinnedUntil > System.currentTimeMillis()
            val endPoll = com.wanderwildwood.kotozute.signalstore.Polls.decode(m.poll)
                ?.takeIf { m.outgoing && !it.ended }
                ?.let { { confirmEndPoll(messageId) } }
            val forwardable = if (callLine || unsent) null else forwardableOf(m, saved)
            val forward = forwardable?.let { f -> { pickForwardTarget(listOf(f)) } }
            val author = m.senderUuid
            // Worked out when the menu opens, not for every row drawn: it asks who is blocked.
            val privately: () -> (() -> Unit)? = {
                signalRepo.privateReplyTo(threadKey, outgoing, author)?.let { to ->
                    { replyPrivately(to, senderNames[author].orEmpty(), sentAt) }
                }
            }
            val entries: () -> List<Entry> = {
                when {
                    // Nothing to react to, reply to or take back: nobody has it.
                    callLine -> listOf(Entry(Act.DELETE, getString(R.string.signal_delete_for_me)) {
                        confirmDeleteForMe(listOf(messageId))
                    })
                    unsent -> unsentEntries(messageId, body)
                    else -> messageEntries(
                        body, messageId, mine, outgoing, sentAt, saved, canEditHere = editable, info = details,
                        forward = forward, history = history, pinned = pinnedNow, endPoll = endPoll, privately = privately()
                    )
                }
            }
            val record = Chosen(messageId, sentAt, if (callLine) "" else body, callLine, unsent, forwardable, entries)
            current = record
            // A chosen message re-bound -- an edit, a receipt -- is chosen as it is now.
            if (chosen.containsKey(messageId)) chosen[messageId] = record
            b.root.isActivated = chosen.containsKey(messageId)
            val listener = android.view.View.OnLongClickListener {
                toggleChosen(record)
                true
            }
            b.body.setOnLongClickListener(listener)
            // An attachment with no caption is still a message, and still something to react
            // to. Without this it was the one kind that answered no gesture at all.
            b.image.setOnLongClickListener(listener)
            b.attachment.setOnLongClickListener(listener)
            // Now that a tap on them opens who reacted, they take the long-press too.
            b.reactions.setOnLongClickListener(listener)

            // A picture of an album, held on its own, opens its message's entries for that
            // picture -- so "Save" saves the one held -- as the SMS thread opens a menu for a
            // held picture rather than choosing the message.
            bindAttachment(m) { tile ->
                if (unsent) showEntries(unsentEntries(messageId, body))
                else showEntries(
                    messageEntries(
                        body, messageId, mine, outgoing, sentAt, tile, canEditHere = editable, info = details,
                        forward = forward, history = history, pinned = pinnedNow, endPoll = endPoll, privately = privately()
                    )
                )
            }

            // A tap opens it. The picture on screen is a thumbnail sized for a message list,
            // which is the "only very small" in the report -- the full copy is what gets
            // handed to a viewer here. A voice note keeps its own tap, which plays it.
            val downloadable = downloadableAttachment(m)
            if (downloadable != null && downloadable.gif && m.attachments.let {
                    runCatching { JSONArray(it).length() == 1 }.getOrDefault(false)
                }) {
                // A GIF plays where it is, once, rather than opening somewhere else.
                val play = android.view.View.OnClickListener { toggleGif(downloadable, b) }
                b.image.setOnClickListener(play)
                b.attachment.setOnClickListener(play)
            } else if (downloadable != null) {
                b.image.setOnClickListener { openAttachment(downloadable) }
                if (!b.attachment.hasOnClickListeners()) {
                    b.attachment.setOnClickListener { openAttachment(downloadable) }
                }
            } else {
                b.image.setOnClickListener(null)
            }

            if (m.update) drawAsUpdate()
        }

        /**
         * A line saying what changed -- a timer set, a group renamed -- drawn as upstream draws
         * its update rows (`conversation_item_update.xml`): centred, smaller, and with no bubble.
         *
         * Last in [bind] on purpose. Everything above has already put the row on its author's
         * side in a bubble, and a recycled holder carries whatever the previous message left,
         * so this undoes exactly the parts that make a line look like something somebody said.
         * "You set the timer" in Note to Self came out as a bubble on the wrong side.
         */
        private fun drawAsUpdate() {
            listOf(b.sender, b.imageFrame, b.album, b.attachment, b.quote, b.reactions, b.status)
                .forEach { it.setVisible(false) }
            (b.body.layoutParams as? android.widget.LinearLayout.LayoutParams)
                ?.let { lp -> lp.gravity = Gravity.CENTER_HORIZONTAL; b.body.layoutParams = lp }
            b.body.textAlignment = android.view.View.TEXT_ALIGNMENT_CENTER
            b.body.background = null
            textViewStyler.setTextSize(b.body, TextViewStyler.SIZE_SECONDARY)
        }

        /**
         * What this message is replying to.
         *
         * Signal identifies a quote by the timestamp of what it answers, so the original is
         * found by date within this thread -- two messages sharing a millisecond in one
         * conversation is not a case worth carrying an author column for.
         *
         * A thread starts empty and fills from the day this phone was linked, so the quoted
         * message is often simply not here. That says so rather than showing nothing, because
         * a reply with no visible antecedent is the confusion this is meant to remove.
         */
        private fun bindQuote(m: SignalMessage) {
            if (m.quoteTs == 0L) {
                b.quote.setVisible(false)
                return
            }
            if (m.quoteGroupId.isNotEmpty()) {
                bindPrivateQuote(m.quoteGroupId, m.quoteTs)
                return
            }
            val original = messageSentAt(m.quoteTs)
            b.quote.text = when {
                original == null -> getString(R.string.signal_quote_missing)
                else -> quoteParts(original).let { (who, snippet) ->
                    getString(R.string.signal_quote, who, snippet)
                }
            }
            // A tap goes to what it answers, as in Signal. Only when that is here to go to.
            b.quote.setOnClickListener(original?.let { o -> View.OnClickListener { jumpTo(o.date) } })
            b.quote.setVisible(true)
        }

        /**
         * The quote of a private reply: what it answers was said in a group, so it is looked up
         * there and the group is named beside the person. A tap opens the group at it.
         */
        private fun bindPrivateQuote(groupId: String, sentAt: Long) {
            val group = signalRepo.getGroupTitle(groupId)
            val key = "group:$groupId"
            val original = if (group == null) null else signalRepo.getMessageAt(key, sentAt)
            val name = group?.ifBlank { getString(R.string.signal_quote_a_group) }
            b.quote.text = when {
                name == null -> getString(R.string.signal_quote_group_missing)
                original == null -> getString(R.string.signal_quote_missing_in_group, name)
                else -> quoteParts(original).let { (who, snippet) ->
                    getString(R.string.signal_quote_in_group, who, name, snippet)
                }
            }
            b.quote.setOnClickListener(original?.let {
                View.OnClickListener {
                    startActivity(SignalConversationsActivity.intentFor(
                        this@SignalThreadActivity, key, group.orEmpty(), messageAt = sentAt
                    ))
                }
            })
            b.quote.setVisible(true)
        }

        /**
         * Reactions others have put on this message.
         *
         * Counted per emoji and shown most-used first, the same reading the SMS thread
         * gives them -- but all of them rather than only the top one, because a Signal
         * message can genuinely carry several and there is room on a line of its own.
         */
        private fun bindReactions(m: SignalMessage) {
            if (m.reactions.isBlank()) {
                b.reactions.setVisible(false)
                return
            }
            val counts = LinkedHashMap<String, Int>()
            runCatching { JSONArray(m.reactions) }.getOrNull()?.let { arr ->
                for (i in 0 until arr.length()) {
                    val emoji = arr.optJSONObject(i)?.optString("emoji").orEmpty()
                    if (emoji.isNotEmpty()) counts[emoji] = (counts[emoji] ?: 0) + 1
                }
            }
            if (counts.isEmpty()) {
                b.reactions.setVisible(false)
                return
            }
            b.reactions.text = counts.entries
                .sortedByDescending { it.value }
                // A non-breaking space, so the count cannot wrap away from its emoji.
                .joinToString("  ") { (emoji, n) -> if (n == 1) emoji else "$emoji\u00a0$n" }
            b.reactions.setVisible(true)
            // A tap says who, as in Signal. Read off [m] now: the holder is recycled.
            val messageId = m.id
            val reactions = m.reactions
            b.reactions.setOnClickListener { showReactors(messageId, reactions) }
        }

        /**
         * @param menuFor opens the long-press menu for one picture of an album, so "Save a
         *   copy…" saves the one that was pressed rather than always the first.
         */
        private fun bindAttachment(m: SignalMessage, menuFor: (SavedAttachment?) -> Unit) {
            // A GIF playing in this row is left to play while the row still shows it -- the
            // Realm listener rebinds on every change, and a rebind would otherwise cut it
            // off. A row recycled onto another message stops it.
            if (gifRow === b) {
                val showing = runCatching { JSONArray(m.attachments).optJSONObject(0)?.optString("id") }
                    .getOrNull()
                if (showing != null && showing == gifId) return
                stopGif()
            }
            b.gifPlayer.setVisible(false)
            b.playOverlay.setVisible(false)
            // ⚠ Cleared here because only some rows set it. A voice note's or a GIF's tap
            // stayed on the view when the row was recycled onto an ordinary attachment, and
            // `bind` only sets one when there is none.
            b.attachment.setOnClickListener(null)
            // Hidden until bindVoiceNote shows it, and forgotten so a tick does not redraw a
            // recycled row as somebody else's voice note.
            voiceId = null
            b.voiceNote.setVisible(false)
            b.image.tag = null
            b.image.setVisible(false)
            b.attachment.setVisible(false)
            b.image.setImageDrawable(null)
            // Drawn with the picture and gone with it: an empty frame would be a dot in the row.
            b.imageFrame.foreground = null
            b.album.removeAllViews()
            b.album.setVisible(false)
            if (m.attachments.isBlank() || m.viewOnce) return

            val all = runCatching { JSONArray(m.attachments) }.getOrNull() ?: return
            // ⚠ Every attachment was always received and kept -- SignalReceiver and the
            // history import both store the whole list. Only this drew nothing past the
            // first, so an album of four arrived as one picture.
            if (all.length() > 1) {
                bindAlbum(all, menuFor, m.id.takeIf { !m.outgoing }, m.outgoing)
                return
            }
            val first = all.optJSONObject(0) ?: return
            val id = first.optString("id")
            // ⚠ `type`, not `contentType`. Every writer of this array uses `type` --
            // SignalReceiver for what arrives, outgoingAttachmentsJson for what is sent, and
            // SignalHistoryImporter for what is brought in -- and every reader asked for
            // `contentType`, which nothing writes. So the type was always blank, the
            // image branch below was never taken, and an incoming photo was drawn as
            // "Attachment: signal-2026-09-13-103410.jpeg" instead of as the photo.
            //
            // The exporter had it right all along: it reads `type` here and writes
            // `contentType` into the export format, which is where that name belongs.
            val type = first.optString("type")

            // Our own sent attachments carry no id: Signal assigns one on upload and does
            // not report it back. There is nothing to fetch, but the sender should still
            // see that the message carried something.
            if (id.isBlank()) {
                // ⚠ Named before it is described. Our own sent attachments carry no id --
                // Signal assigns one on upload and does not report it back -- so this branch
                // is every message this phone has sent, and it ran *before* the voice-note
                // check below. A recording the sender had just made read back to them as
                // "Attachment (audio/aac)" while the recipient saw a voice message.
                //
                // There is still nothing to play: no id means nothing to fetch. But saying
                // what it is costs nothing and is the difference between a thread that
                // reflects what was sent and one that does not.
                b.attachment.text = if (isVoiceNote(first, type)) {
                    getString(R.string.signal_voice_message)
                } else {
                    getString(
                        R.string.signal_attachment_other,
                        type.ifBlank { getString(R.string.signal_attachment_image) }
                    )
                }
                b.attachment.setVisible(true)
                return
            }

            // A voice note is a message, not a file. `voice` is the flag the sender set;
            // the type check is the fallback for anything filed before that flag was read,
            // and for a client whose voice notes are not AAC.
            //
            // ⚠ Only when there is an id to fetch. Our own sent recordings have none -- the
            // branch above has already returned for those -- so this never offers a play
            // button for something that cannot be played.
            if (isVoiceNote(first, type)) {
                bindVoiceNote(id, first.optBoolean("pending"), m.id.takeIf { !m.outgoing })
                return
            }

            if (!SignalAttachment.hasStill(type)) {
                b.attachment.text = getString(
                    R.string.signal_attachment_other,
                    first.optString("filename").ifBlank { type.ifBlank { id } }
                )
                b.attachment.setVisible(true)
                return
            }

            // A GIF keeps its label under the picture, so it says it will play: its first
            // frame on its own looks exactly like a photo.
            val gif = isGif(first, type)
            // A video's first frame alone reads as a photo, so it carries upstream's play
            // mark (VideoSlide.hasPlayOverlay: a video that is not a GIF).
            val video = type.startsWith("video/") && !gif
            fun labelUnderStill() {
                b.imageFrame.foreground = PictureFrame.of(this@SignalThreadActivity, m.outgoing)
                b.playOverlay.setVisible(video)
                if (gif) {
                    b.attachment.setText(R.string.signal_gif_play)
                    b.attachment.setVisible(true)
                } else {
                    b.attachment.setVisible(false)
                }
            }

            // Tagged so a recycled holder that has moved on does not get someone
            // else's picture when this comes back, and so a GIF finishing knows whether
            // this row is still its own.
            b.image.tag = id

            imageCache.get(id)?.let {
                b.image.setImageBitmap(it)
                b.image.setVisible(true)
                labelUnderStill()
                return
            }

            b.attachment.text = getString(
                if (gif) R.string.signal_gif_play else R.string.signal_attachment_image
            )
            b.attachment.setVisible(true)

            // One fetch per picture, however many times it is bound.
            //
            // Every bind used to start its own thread. The Find bar calls
            // notifyDataSetChanged() on every keystroke and the Realm listener calls it on
            // every change, so typing six characters in a thread with three pictures on
            // screen started eighteen threads, each doing a full pinned-TLS handshake and
            // downloading the same bytes again, each holding a decoded bitmap. Scrolling
            // did the same, and with an eight-entry cache scrolling back up refetched
            // everything. On the Kompakt that is thread and heap growth driven by typing.
            if (!inFlight.add(id)) return

            thread(isDaemon = true) {
                val bytes = signalRepo.loadAttachment(id)
                // Bounded to the width it is drawn at. See [SignalAttachment.decodeBounded]:
                // decoding a phone photo unsampled costs tens of megabytes for a thumbnail a
                // few hundred pixels wide, and the cache below would hold several at once.
                // ⚠ **Bounded by the panel, not by the measured view.** `sampleSizeFor`
                // caps *both* sides, so binding this to the view's width under-decodes a
                // portrait: the view is at most 240dp wide but can be 320dp tall, and the
                // bitmap would come back short of that and be upscaled. THUMBNAIL_EDGE is
                // 480px, above the ~420px that 320dp comes to on this panel, so it covers
                // either orientation. Raising the layout's cap past that means raising this.
                // A video -- which is what a GIF from Signal usually is -- by its first frame.
                val bmp = bytes?.let { SignalAttachment.decodeStill(it, type) }
                if (bmp != null) imageCache.put(id, bmp)
                // There and not readable is said as that, not as "not downloaded".
                val locked = bytes == null && runCatching { signalRepo.attachmentsLocked() }.getOrDefault(false)
                runOnUiThread {
                    inFlight.remove(id)
                    // The holder that started this may have been recycled onto another
                    // message, so redraw the list rather than this one view: whichever row
                    // now shows this picture picks it up from the cache on its next bind.
                    if (bmp == null) {
                        if (b.image.tag == id) {
                            b.attachment.text = getString(
                                if (locked) R.string.signal_attachment_locked
                                else R.string.signal_attachment_unavailable
                            )
                        }
                        return@runOnUiThread
                    }
                    if (b.image.tag == id) {
                        b.image.setImageBitmap(bmp)
                        b.image.setVisible(true)
                        labelUnderStill()
                    } else {
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }

        /**
         * Several attachments sent as one message, two across.
         *
         * Each tile is its own attachment: a tap opens that one, a long press offers that one.
         * A tile with nothing to draw -- a video, a file, our own sent copy (no id) or one
         * never fetched -- says what it is instead, as the single-attachment row does.
         *
         * A voice note among them is not a tile: it gets the row's own player under the
         * tiles, the one [bindVoiceNote] gives a voice note sent alone. The row has one
         * player, so that is the first voice note that is on the phone; any other is a tile
         * that says "Voice message" and opens on a tap like any file.
         *
         * @param listenedId the message to mark listened when its voice note plays, or null
         *   for our own.
         */
        private fun bindAlbum(all: JSONArray, menuFor: (SavedAttachment?) -> Unit, listenedId: String?, outgoing: Boolean) {
            val inflater = LayoutInflater.from(b.album.context)
            var playerTaken = false
            for (i in 0 until all.length()) {
                val entry = all.optJSONObject(i) ?: continue
                val voice = isVoiceNote(entry, entry.optString("type"))
                if (voice && !playerTaken && entry.optString("id").isNotBlank() && !entry.optBoolean("pending")) {
                    playerTaken = true
                    bindVoiceNote(entry.optString("id"), pending = false, messageId = listenedId)
                    continue
                }
                val tile = inflater.inflate(R.layout.signal_album_tile, b.album, false)
                val image = tile.findViewById<android.widget.ImageView>(R.id.image)
                DarkMode.keep(image)
                tile.foreground = PictureFrame.of(this@SignalThreadActivity, outgoing)
                val label = tile.findViewById<android.widget.TextView>(R.id.label)
                val id = entry.optString("id")
                val type = entry.optString("type")
                val onPhone = id.isNotBlank() && !entry.optBoolean("pending")
                val saved = if (onPhone) {
                    SavedAttachment(id, entry.optString("filename"), type)
                } else null

                label.text = when {
                    !onPhone && id.isNotBlank() -> getString(R.string.signal_attachment_unavailable)
                    voice -> getString(R.string.signal_voice_message)
                    type.startsWith("image/") -> getString(R.string.signal_attachment_image)
                    else -> getString(
                        R.string.signal_attachment_other,
                        entry.optString("filename").ifBlank { type.ifBlank { getString(R.string.signal_attachment_image) } }
                    )
                }
                if (saved != null && SignalAttachment.hasStill(type)) {
                    image.tag = id
                    val cached = imageCache.get(id)
                    if (cached != null) {
                        image.setImageBitmap(cached)
                        label.setVisible(false)
                        tile.findViewById<android.view.View>(R.id.playOverlay)
                            .setVisible(type.startsWith("video/") && !isGif(entry, type))
                    } else {
                        fetchThumbnail(id, type)
                    }
                }
                saved?.let { s -> tile.setOnClickListener { openAttachment(s) } }
                tile.setOnLongClickListener { menuFor(saved); true }
                b.album.addView(tile)
            }
            b.album.setVisible(true)
        }

        /**
         * Fetches one album picture into the cache, then redraws the list so whichever row
         * now holds it picks it up. A tile is never written to directly: by the time the
         * bytes arrive it may have been recycled onto another message.
         */
        private fun fetchThumbnail(id: String, type: String) {
            if (!inFlight.add(id)) return
            thread(isDaemon = true) {
                val bmp = signalRepo.loadAttachment(id)?.let { SignalAttachment.decodeStill(it, type) }
                if (bmp != null) imageCache.put(id, bmp)
                runOnUiThread {
                    inFlight.remove(id)
                    if (bmp != null) adapter.notifyDataSetChanged()
                }
            }
        }

        /**
         * Whether this attachment is something somebody said.
         *
         * `voice` is the flag its sender set. The content type is the fallback, for anything
         * filed before that flag was read and for a client whose voice notes are not AAC --
         * see [com.wanderwildwood.kotozute.signal.VoiceNotes.isPlayableAudio] for why that
         * net is deliberately wide.
         *
         * One function because two places ask, and they must not disagree: the branch for our
         * own sent copies and the branch for everything with an id to fetch.
         */
        /** Whether this message is a voice message: its one attachment, as [isVoiceNote] reads it. */
        private fun isVoiceNoteMessage(m: SignalMessage): Boolean {
            val first = runCatching { JSONArray(m.attachments).optJSONObject(0) }.getOrNull() ?: return false
            return isVoiceNote(first, first.optString("type"))
        }

        private fun isVoiceNote(entry: org.json.JSONObject, type: String): Boolean =
            entry.optBoolean("voice") ||
                com.wanderwildwood.kotozute.signal.VoiceNotes.isPlayableAudio(type)

        /**
         * A voice note: play/pause, a bar to drag through it, and "0:42 / 3:10".
         *
         * Upstream's `AudioView`, kept to what this panel can afford. No waveform: on a screen
         * that redraws sixty times a second it is cheap, here it is an expensive drawing of
         * nothing anybody needs. The bar moves once a second while playing (see `voiceTick`),
         * never animates, and the button swaps its icon rather than morphing into the other.
         *
         * ⚠ The play state is read from [SignalVoicePlayer] rather than kept in the holder,
         * because holders are recycled: a holder that scrolled away while playing would
         * otherwise carry "playing" onto whatever message it was reused for. [voiceId] only
         * says which note this row shows, and is cleared in bindAttachment.
         */
        private fun bindVoiceNote(id: String, pending: Boolean, messageId: String? = null) {
            if (pending) {
                // Nothing to play: the bytes never arrived. Said plainly rather than offering
                // a button that does nothing.
                b.attachment.setVisible(true)
                b.attachment.setText(R.string.signal_voice_message_unavailable)
                b.attachment.setOnClickListener(null)
                return
            }
            voiceId = id
            voiceDragging = false
            b.voiceNote.setVisible(true)
            drawVoice()

            b.voicePlayPause.setOnClickListener {
                toggleVoiceNote(id) {
                    // Played is listened to: upstream's viewed receipt for a voice note.
                    if (messageId != null) signalRepo.markListened(messageId)
                }
            }

            b.voiceSpeed.setOnClickListener {
                val next = VoiceSpeed.after(SignalVoicePlayer.speed)
                prefs.voiceSpeedTenths.set((next * 10).toInt())
                SignalVoicePlayer.speed = next
            }

            b.voiceSeek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                private var wasPlaying = false

                override fun onProgressChanged(bar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                    // Where the thumb would land, while it is held. Only on the user's own
                    // moves: a tick sets the bar too, and draws its own time.
                    if (fromUser && voiceId == id) drawVoiceTime(id, progress)
                }

                // Upstream's `AudioView.SeekBarModifiedListener`: pause while held, then jump
                // and carry on if it was playing; a paused note just moves.
                override fun onStartTrackingTouch(bar: android.widget.SeekBar) {
                    voiceDragging = true
                    wasPlaying = SignalVoicePlayer.isCurrent(id) && SignalVoicePlayer.isPlaying
                    if (wasPlaying) SignalVoicePlayer.pause()
                }

                override fun onStopTrackingTouch(bar: android.widget.SeekBar) {
                    voiceDragging = false
                    SignalVoicePlayer.seekTo(id, bar.progress)
                    if (wasPlaying && SignalVoicePlayer.isCurrent(id)) {
                        SignalVoicePlayer.resume(this@SignalThreadActivity)
                    }
                }
            })
        }

        /** Which voice note this row shows, or null. Not whether it plays -- see [bindVoiceNote]. */
        var voiceId: String? = null
            private set

        /** The bar is held: a tick must not pull the thumb out from under the finger. */
        private var voiceDragging = false

        /** Bring this row's player up to date with [SignalVoicePlayer]. A no-op on other rows. */
        fun drawVoice() {
            val id = voiceId ?: return
            if (voiceDragging) return
            val playing = SignalVoicePlayer.isCurrent(id) && SignalVoicePlayer.isPlaying
            // Only when it changes: setImageResource invalidates even for the same picture,
            // and this runs on every tick.
            if (b.voicePlayPause.tag != playing) {
                b.voicePlayPause.tag = playing
                b.voicePlayPause.setImageResource(if (playing) R.drawable.exo_icon_pause else R.drawable.exo_icon_play)
                b.voicePlayPause.contentDescription =
                    getString(if (playing) R.string.signal_voice_pause else R.string.signal_voice_play)
            }

            if (b.voiceSpeed.tag != SignalVoicePlayer.speed) {
                b.voiceSpeed.tag = SignalVoicePlayer.speed
                val shown = java.text.DecimalFormat("0.#").format(SignalVoicePlayer.speed)
                b.voiceSpeed.text = getString(R.string.signal_voice_speed, shown)
                b.voiceSpeed.contentDescription = getString(R.string.signal_voice_speed_cd, shown)
            }

            // Its length is only known once it has been loaded -- Signal's attachment record
            // carries none we keep -- so a note never played this session has a bar that
            // does not move yet, and says what it is instead of a time.
            val length = SignalVoicePlayer.durationOf(id)?.takeIf { it > 0 }
            b.voiceSeek.isEnabled = length != null
            b.voiceSeek.max = length ?: 1
            val at = SignalVoicePlayer.positionOf(id)
            b.voiceSeek.progress = if (length != null) at.coerceIn(0, length) else 0
            drawVoiceTime(id, at)
        }

        private fun drawVoiceTime(id: String, at: Int) {
            val length = SignalVoicePlayer.durationOf(id)?.takeIf { it > 0 }
            b.voiceTime.text = if (length == null) {
                getString(R.string.signal_voice_message)
            } else {
                getString(R.string.signal_voice_time, voiceClock(at.coerceIn(0, length)), voiceClock(length))
            }
        }
    }

    /**
     * Bounded by memory, not by how many pictures are in it.
     *
     * ⚠ It used to hold eight entries, whatever they weighed. Eight thumbnails is eight
     * megabytes or four hundred depending entirely on what somebody sent, so the bound did
     * not bound anything. An eighth of the heap is the ceiling Android's own guidance gives
     * for a bitmap cache, and it is what Glide's `MemorySizeCalculator` -- which is what
     * upstream's thumbnails are sized by -- works out from.
     */
    private val imageCache =
        object : LruCache<String, android.graphics.Bitmap>(
            (Runtime.getRuntime().maxMemory() / 8).coerceIn(2L * 1024 * 1024, 32L * 1024 * 1024).toInt()
        ) {
            override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
                SignalAttachment.bitmapBytes(value)
        }

    /** Attachment ids currently being fetched, so a rebind does not fetch them again. */
    private val inFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())
}
