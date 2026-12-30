package com.wanderwildwood.kotozute.feature.desktopsync

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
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
    fun syncs(book: ContactBook) = book.type in syncing
    fun local(book: ContactBook) = book.type == null ||
        listOf("local", "phone", "device", "sim").any { book.type.lowercase().contains(it) }

    val usable = held.filterKeys { (syncs(it) || local(it)) && !readOnly(it) }
    return usable.filterKeys(::syncs).maxByOrNull { it.value }?.key
        ?: usable.maxByOrNull { it.value }?.key
        ?: ContactBook(null, null)
}

/** What a browser asked to have saved, cleaned, or null when there is nobody in it. */
internal class NewContact private constructor(val name: String, val numbers: List<String>, val emails: List<String>) {
    companion object {
        private const val MAX_NAME = 200
        private const val MAX_EACH = 20

        fun of(name: String, numbers: List<String>, emails: List<String> = emptyList()): NewContact? {
            val cleanName = name.replace(Regex("\\s+"), " ").trim().take(MAX_NAME)
            val cleanNumbers = numbers.map { it.trim() }
                .filter { n -> n.length <= 50 && n.any(Char::isDigit) }.distinct().take(MAX_EACH)
            val cleanEmails = emails.map { it.trim() }
                .filter { it.length <= 250 && it.contains('@') }.distinct().take(MAX_EACH)
            if (cleanName.isEmpty() || (cleanNumbers.isEmpty() && cleanEmails.isEmpty())) return null
            return NewContact(cleanName, cleanNumbers, cleanEmails)
        }
    }
}

/** The person on a contact card, for the page to show and save, or null when it cannot be read. */
internal fun readCard(vcard: String): Card? {
    val card = runCatching { Ezvcard.parse(vcard).first() }.getOrNull() ?: return null
    val structured = card.structuredName
    val name = card.formattedName?.value?.takeIf { it.isNotBlank() }
        ?: listOfNotNull(structured?.given, structured?.family).joinToString(" ")
    val numbers = card.telephoneNumbers.mapNotNull { it.text ?: it.uri?.number }.filter { it.isNotBlank() }.distinct()
    val emails = card.emails.mapNotNull { it.value }.filter { it.isNotBlank() }.distinct()
    if (name.isBlank() && numbers.isEmpty() && emails.isEmpty()) return null
    return Card(name.trim(), numbers, emails)
}

internal class Card(val name: String, val numbers: List<String>, val emails: List<String>)

/** Whether [address] is somebody's telephone number: not a short code, a word or an email. */
internal fun isPersonsNumber(address: String): Boolean =
    address.count(Char::isDigit) >= 7 && address.none { it.isLetter() || it == '@' }

/** Adds people to the phone's contacts for the browser. */
internal class NewContactStore(private val context: Context) {

    fun allowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** Writes [contact]; throws when the contacts store will not take it. */
    fun save(contact: NewContact) {
        val book = bookForNewContact(held(), syncingTypes(), ::readOnly)
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_NAME, book.name)
                .withValue(RawContacts.ACCOUNT_TYPE, book.type)
                .build()
        )
        fun row(mime: String, vararg values: Pair<String, Any>) {
            ops += ContentProviderOperation.newInsert(Data.CONTENT_URI)
                .withValueBackReference(Data.RAW_CONTACT_ID, 0)
                .withValue(Data.MIMETYPE, mime)
                .apply { values.forEach { (column, value) -> withValue(column, value) } }
                .build()
        }
        // The provider splits a display name into given and family by the phone's own rules.
        row(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to contact.name)
        contact.numbers.forEach { row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to it, Phone.TYPE to Phone.TYPE_MOBILE) }
        contact.emails.forEach { row(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to it, Email.TYPE to Email.TYPE_OTHER) }
        context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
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
