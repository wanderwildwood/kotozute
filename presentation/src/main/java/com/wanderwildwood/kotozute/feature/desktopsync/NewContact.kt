package com.wanderwildwood.kotozute.feature.desktopsync

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.OperationApplicationException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.PhoneLookup
import android.provider.ContactsContract.RawContacts
import android.telephony.PhoneNumberUtils
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.feature.lock.UnlockActivity
import ezvcard.Ezvcard
import timber.log.Timber
import java.lang.ref.WeakReference

/** An address book on the phone: an account's, or the phone's own when both are null. */
internal data class ContactBook(val name: String?, val type: String?)

/** Accounts whose contacts go up to a server, known by name; the phone is asked for any others. */
private val KNOWN_SYNCING = setOf(
    "at.bitfire.davdroid.address_book", "com.google", "com.nextcloud.client",
    "com.etesync.syncadapter.address_book",
)

/** Whether [book] keeps what is written to it: one that syncs, or the phone's own, and not a messenger's list. */
internal fun takesChanges(book: ContactBook, syncing: Set<String>): Boolean =
    book.type == null || book.type in syncing ||
        listOf("local", "phone", "device", "sim").any { book.type.lowercase().contains(it) }

/**
 * Where a new contact belongs, by the rule the Connections app follows: the syncing address book
 * holding the most people, so it reaches the other devices as the rest do; failing that,
 * wherever this phone keeps most of them; failing that, the phone itself.
 *
 * A messenger's own list is never chosen: its sync would remove what was written there.
 */
internal fun bookForNewContact(
    held: Map<ContactBook, Int>,
    syncing: Set<String>,
    readOnly: (ContactBook) -> Boolean = { false },
): ContactBook {
    val usable = held.filterKeys { takesChanges(it, syncing) && !readOnly(it) }
    return usable.filterKeys { it.type in syncing }.maxByOrNull { it.value }?.key
        ?: usable.maxByOrNull { it.value }?.key
        ?: ContactBook(null, null)
}

/** First and last name out of a name written as one: the last word is the last name. */
internal fun nameParts(name: String): Pair<String, String> {
    val words = name.trim().split(Regex("\\s+"))
    return if (words.size < 2) name.trim() to "" else words.dropLast(1).joinToString(" ") to words.last()
}

/** The person on a contact card, for the page to show and save, or null when it cannot be read. */
internal fun readCard(vcard: String): Card? {
    val card = runCatching { Ezvcard.parse(vcard).first() }.getOrNull() ?: return null
    val structured = card.structuredName
    val given = (listOfNotNull(structured?.given) + structured?.additionalNames.orEmpty())
        .filter { it.isNotBlank() }.joinToString(" ").trim()
    val family = structured?.family?.trim().orEmpty()
    val name = card.formattedName?.value?.takeIf { it.isNotBlank() }
        ?: listOf(given, family).filter { it.isNotEmpty() }.joinToString(" ")
    val numbers = card.telephoneNumbers.mapNotNull { it.text ?: it.uri?.number }.filter { it.isNotBlank() }.distinct()
    val emails = card.emails.mapNotNull { it.value }.filter { it.isNotBlank() }.distinct()
    if (name.isBlank() && numbers.isEmpty() && emails.isEmpty()) return null
    val company = card.organization?.values?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
    // A business's card has its name in both places; it is not a person's.
    val (first, last) = when {
        given.isNotEmpty() || family.isNotEmpty() -> given to family
        name.trim() == company -> "" to ""
        else -> nameParts(name)
    }
    return Card(name.trim(), first, last, company, numbers, emails)
}

internal class Card(
    val name: String,
    val first: String,
    val last: String,
    val company: String,
    val numbers: List<String>,
    val emails: List<String>,
)

/** Whether [address] is somebody's telephone number: not a short code, a word or an email. */
internal fun isPersonsNumber(address: String): Boolean =
    address.count(Char::isDigit) >= 7 && address.none { it.isLetter() || it == '@' }

/** Adds people to the phone's contacts, and changes them, for the browser. */
internal class NewContactStore(private val context: Context) {

    fun allowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** Adds [form] as somebody new; throws when the contacts store will not take it. */
    fun add(form: ContactForm) {
        val book = bookForNewContact(held(), syncingTypes(), ::readOnly)
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_NAME, book.name)
                .withValue(RawContacts.ACCOUNT_TYPE, book.type)
                .build()
        )
        form.changes(emptyList()).filterIsInstance<ContactChange.Add>().forEach { change ->
            ops += insert(change).withValueBackReference(Data.RAW_CONTACT_ID, 0).build()
        }
        context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
    }

    /** Somebody already on the phone: which entry of theirs is edited, and whether they have others. */
    class Entry(val id: Long, val version: Long, val rows: List<ContactRow>, val more: Boolean)

    /** The entry of whoever has [number], the one called [name] first; null when there is none this app may change. */
    fun find(number: String, name: String?): Entry? {
        val people = mutableListOf<Pair<Long, String?>>()
        context.contentResolver.query(
            Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
            arrayOf(PhoneLookup._ID, PhoneLookup.DISPLAY_NAME), null, null, null,
        )?.use { c -> while (c.moveToNext()) people += c.getLong(0) to c.getString(1) }
        val person = (people.firstOrNull { it.second == name } ?: people.firstOrNull())?.first ?: return null

        val syncing = syncingTypes()
        val entries = mutableListOf<Triple<Entry, Boolean, Boolean>>()
        var all = 0
        context.contentResolver.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.VERSION, RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE),
            "${RawContacts.CONTACT_ID}=? AND ${RawContacts.DELETED}=0", arrayOf(person.toString()), null,
        )?.use { c ->
            while (c.moveToNext()) {
                all++
                val book = ContactBook(c.getString(2), c.getString(3))
                if (!takesChanges(book, syncing) || readOnly(book)) continue
                val rows = rows(c.getLong(0))
                val holds = rows.any { it.mime == Phone.CONTENT_ITEM_TYPE && PhoneNumberUtils.compare(it.values[Phone.NUMBER], number) }
                entries += Triple(Entry(c.getLong(0), c.getLong(1), rows, false), holds, book.type in syncing)
            }
        }
        val best = entries.maxByOrNull { (_, holds, syncs) -> (if (holds) 2 else 0) + (if (syncs) 1 else 0) }?.first ?: return null
        return Entry(best.id, best.version, best.rows, all > 1)
    }

    /** Changes entry [id] to say what [form] does. False when it changed on the phone after [version] was read. */
    fun edit(id: Long, version: Long, form: ContactForm): Boolean {
        val held = rows(id)
        val changes = form.changes(held)
        if (changes.isEmpty()) return true
        val ops = arrayListOf(
            ContentProviderOperation.newAssertQuery(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id))
                .withSelection("${RawContacts.VERSION}=? AND ${RawContacts.DELETED}=0", arrayOf(version.toString()))
                .withExpectedCount(1).build()
        )
        changes.forEach { change ->
            ops += when (change) {
                is ContactChange.Add -> insert(change).withValue(Data.RAW_CONTACT_ID, id).build()
                is ContactChange.Update ->
                    ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Data.CONTENT_URI, change.id))
                        .apply { change.values.forEach { (column, value) -> withValue(column, value) } }.build()
                is ContactChange.Remove ->
                    ContentProviderOperation.newDelete(ContentUris.withAppendedId(Data.CONTENT_URI, change.id)).build()
            }
        }
        return try {
            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        } catch (e: OperationApplicationException) {
            false
        }
    }

    /** The words the phone has for a type the form has no choice for, like Main or Fax. */
    fun typeName(row: ContactRow): String {
        val type = row.values["data2"]?.toIntOrNull() ?: 0
        return if (row.mime == Email.CONTENT_ITEM_TYPE) Email.getTypeLabel(context.resources, type, row.values["data3"]).toString()
        else Phone.getTypeLabel(context.resources, type, row.values["data3"]).toString()
    }

    private fun insert(change: ContactChange.Add) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, change.mime)
        .apply { change.values.forEach { (column, value) -> withValue(column, value) } }

    private fun rows(entry: Long): List<ContactRow> {
        val columns = (1..10).map { "data$it" }
        val rows = mutableListOf<ContactRow>()
        context.contentResolver.query(
            Data.CONTENT_URI, (listOf(Data._ID, Data.MIMETYPE) + columns).toTypedArray(),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE} IN (${SHOWN.joinToString { "?" }})",
            arrayOf(entry.toString()) + SHOWN, Data._ID,
        )?.use { c ->
            while (c.moveToNext()) {
                rows += ContactRow(c.getLong(0), c.getString(1), columns.withIndex().associate { (i, name) -> name to c.getString(i + 2) })
            }
        }
        return rows
    }

    private fun held(): Map<ContactBook, Int> {
        val counts = mutableMapOf<ContactBook, Int>()
        context.contentResolver.query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE),
            "${RawContacts.DELETED}=0", null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val book = ContactBook(c.getString(0), c.getString(1))
                counts[book] = (counts[book] ?: 0) + 1
            }
        }
        return counts
    }

    private fun syncingTypes(): Set<String> = KNOWN_SYNCING + runCatching {
        ContentResolver.getSyncAdapterTypes()
            .filter { it.authority == ContactsContract.AUTHORITY && it.supportsUploading() }
            .map { it.accountType }
    }.getOrDefault(emptyList())

    /**
     * An address book the server only lets be read. Its app keeps that to itself, so a store
     * that cannot be asked counts as writable, as it does in Connections.
     */
    private fun readOnly(book: ContactBook): Boolean {
        val account = android.accounts.Account(book.name ?: return false, book.type ?: return false)
        return runCatching {
            android.accounts.AccountManager.get(context).getUserData(account, "read_only") != null
        }.getOrDefault(false)
    }

    /**
     * Puts the question on the phone, since only its own screen can answer it: at once when
     * Messaging is open there, and otherwise when it is next opened ([ContactsQuestion]). A
     * notification leads there too, but MuditaOS has no list of them to tap one in.
     */
    fun askOnPhone() {
        ContactsQuestion.ask()
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.desktop_sync_contacts_channel),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { setShowBadge(false) }
            )
        }
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, AllowContactsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val words = context.getString(R.string.desktop_sync_contacts_ask)
        runCatching {
            manager.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setContentTitle(context.getString(R.string.settings_desktop_sync_title))
                    .setContentText(words)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(words))
                    .setSmallIcon(R.drawable.ic_sync_black_24dp)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        }.onFailure { Timber.w(it, "Desktop Sync: could not ask about contacts") }
    }

    companion object {
        private const val CHANNEL_ID = "desktop_sync_contacts"
        private val SHOWN = arrayOf(
            StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, Organization.CONTENT_ITEM_TYPE,
            StructuredPostal.CONTENT_ITEM_TYPE, Event.CONTENT_ITEM_TYPE, Note.CONTENT_ITEM_TYPE,
        )
        const val NOTIFICATION_ID = 0x5C0A
    }
}

/** Whether a browser's question about contacts still waits for one of this app's screens. */
internal object ContactsQuestion {
    private val main = Handler(Looper.getMainLooper())
    private var waiting = false
    private var shown: WeakReference<Activity>? = null

    fun ask() = main.post {
        waiting = true
        shown?.get()?.let(::put)
    }

    /** From the app's own watch on its activities, on the main thread. */
    fun resumed(activity: Activity) {
        shown = WeakReference(activity)
        put(activity)
    }

    fun paused(activity: Activity) {
        if (shown?.get() === activity) shown = null
    }

    private fun put(on: Activity) {
        // Not over the app's lock: whoever holds the phone has yet to show it is theirs.
        if (!waiting || on is AllowContactsActivity || on is UnlockActivity) return
        waiting = false
        if (!NewContactStore(on).allowed()) on.startActivity(Intent(on, AllowContactsActivity::class.java))
    }
}

/**
 * Asks for permission to add contacts, and nothing else, after a browser's first "Add to
 * contacts" ([NewContactStore.askOnPhone]); the page then saves on its next press. Android
 * counts it with reading contacts: where that is allowed already, it says yes without a dialog.
 */
class AllowContactsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NotificationManagerCompat.from(this).cancel(NewContactStore.NOTIFICATION_ID)
        if (NewContactStore(this).allowed()) finish()
        else if (savedInstanceState == null) requestPermissions(arrayOf(Manifest.permission.WRITE_CONTACTS), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        finish()
    }
}
