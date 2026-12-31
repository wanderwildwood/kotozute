package com.wanderwildwood.kotozute.feature.desktopsync

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import org.json.JSONArray
import org.json.JSONObject

/** One line the phone holds about a person: a number, a name, a birthday. */
internal data class ContactRow(val id: Long, val mime: String, val values: Map<String, String?>)

/** What saving does to those lines. A null value empties its column. */
internal sealed class ContactChange {
    data class Add(val mime: String, val values: Map<String, String?>) : ContactChange()
    data class Update(val id: Long, val values: Map<String, String?>) : ContactChange()
    data class Remove(val id: Long) : ContactChange()
}

/** A number or an email address. [id] is its line on the phone, if it has one; no [type] leaves the type as it is. */
internal data class Way(val id: Long?, val value: String, val type: String? = null)

/** A person as the browser's form has them. Without a [birthday] the phone's own is left alone; an empty one takes it away. */
internal data class ContactForm(
    val first: String = "",
    val middle: String = "",
    val last: String = "",
    val company: String = "",
    val numbers: List<Way> = emptyList(),
    val emails: List<Way> = emptyList(),
    val street: String = "",
    val city: String = "",
    val region: String = "",
    val postcode: String = "",
    val country: String = "",
    val birthday: String? = null,
    val note: String = "",
) {
    /** What keeps this from being saved, in words for the page, or null. */
    fun problem(): String? = when {
        (first + middle + last + company).isBlank() -> "A contact needs a name."
        numbers.any { it.id == null && it.value.none(Char::isDigit) } -> "That phone number has no digits in it."
        emails.any { it.id == null && !it.value.contains('@') } -> "That email address is not complete."
        !birthday.isNullOrEmpty() && !isDay(birthday) -> "That birthday is not a day in the calendar."
        else -> null
    }

    /**
     * The least that turns [rows] into this: a line that says the same is not touched, and what
     * the form does not show (a title, a ringtone, a second address) stays as it is.
     */
    fun changes(rows: List<ContactRow>): List<ContactChange> {
        val out = mutableListOf<ContactChange>()

        fun one(
            mime: String, wanted: Map<String, String>, whenNew: Map<String, String> = emptyMap(),
            also: List<String> = emptyList(), which: (ContactRow) -> Boolean = { true },
        ) {
            val row = rows.firstOrNull { it.mime == mime && which(it) }
            val values = wanted.mapValues { (_, value) -> value.ifBlank { null } }
            when {
                row == null -> if (values.values.any { it != null }) {
                    out += ContactChange.Add(mime, values.filterValues { it != null } + whenNew)
                }
                values.all { (column, value) -> row.values[column].orEmpty() == value.orEmpty() } -> Unit
                values.values.all { it == null } && also.all { row.values[it].isNullOrBlank() } ->
                    out += ContactChange.Remove(row.id)
                else -> out += ContactChange.Update(row.id, values)
            }
        }

        fun many(mime: String, ways: List<Way>, value: String, type: String, label: String, types: Map<String, Int>, usual: Int) {
            val held = rows.filter { it.mime == mime }
            val kept = ways.mapNotNull { way -> held.firstOrNull { it.id == way.id } }.map { it.id }.toSet()
            held.filter { it.id !in kept }.forEach { out += ContactChange.Remove(it.id) }
            ways.forEach { way ->
                val row = held.firstOrNull { it.id == way.id }
                val kind = types[way.type]?.toString()
                if (row == null) {
                    out += ContactChange.Add(mime, mapOf(value to way.value, type to (kind ?: usual.toString())))
                    return@forEach
                }
                val changed = mutableMapOf<String, String?>()
                if (row.values[value] != way.value) changed[value] = way.value
                if (kind != null && row.values[type] != kind) {
                    changed[type] = kind
                    changed[label] = null
                }
                if (changed.isNotEmpty()) out += ContactChange.Update(row.id, changed)
            }
        }

        // Each part in its own place, so the phone files them under the last name.
        one(
            StructuredName.CONTENT_ITEM_TYPE,
            mapOf(StructuredName.GIVEN_NAME to first, StructuredName.MIDDLE_NAME to middle, StructuredName.FAMILY_NAME to last),
            also = listOf(StructuredName.PREFIX, StructuredName.SUFFIX),
        )
        many(Phone.CONTENT_ITEM_TYPE, numbers, Phone.NUMBER, Phone.TYPE, Phone.LABEL, PHONE_TYPES, Phone.TYPE_MOBILE)
        many(Email.CONTENT_ITEM_TYPE, emails, Email.ADDRESS, Email.TYPE, Email.LABEL, EMAIL_TYPES, Email.TYPE_HOME)
        one(
            Organization.CONTENT_ITEM_TYPE, mapOf(Organization.COMPANY to company),
            mapOf(Organization.TYPE to Organization.TYPE_WORK.toString()),
            also = listOf(Organization.TITLE, Organization.DEPARTMENT),
        )
        one(
            StructuredPostal.CONTENT_ITEM_TYPE,
            mapOf(
                StructuredPostal.STREET to street, StructuredPostal.CITY to city, StructuredPostal.REGION to region,
                StructuredPostal.POSTCODE to postcode, StructuredPostal.COUNTRY to country,
            ),
            mapOf(StructuredPostal.TYPE to StructuredPostal.TYPE_HOME.toString()),
            also = listOf(StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD),
        )
        birthday?.let { day ->
            one(
                Event.CONTENT_ITEM_TYPE, mapOf(Event.START_DATE to day),
                mapOf(Event.TYPE to Event.TYPE_BIRTHDAY.toString()), which = ::isBirthday,
            )
        }
        one(Note.CONTENT_ITEM_TYPE, mapOf(Note.NOTE to note))
        return out
    }

    companion object {
        val PHONE_TYPES = linkedMapOf(
            "mobile" to Phone.TYPE_MOBILE, "home" to Phone.TYPE_HOME, "work" to Phone.TYPE_WORK, "other" to Phone.TYPE_OTHER,
        )
        val EMAIL_TYPES = linkedMapOf("home" to Email.TYPE_HOME, "work" to Email.TYPE_WORK, "other" to Email.TYPE_OTHER)
        private const val MAX_LINE = 250
        private const val MAX_NOTE = 20_000
        private const val MAX_EACH = 50
        private val DAY = Regex("(\\d{4}|-)-(\\d{2})-(\\d{2})")

        private fun isBirthday(row: ContactRow) = row.values[Event.TYPE] == Event.TYPE_BIRTHDAY.toString()

        /** A day as 1990-05-14, or --05-14 where the year is not known. */
        fun isDay(day: String): Boolean {
            val (year, month, date) = DAY.matchEntire(day)?.destructured ?: return false
            val y = year.toIntOrNull() ?: 2000
            val long = when (month.toInt()) {
                1, 3, 5, 7, 8, 10, 12 -> 31
                4, 6, 9, 11 -> 30
                2 -> if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28
                else -> 0
            }
            return date.toInt() in 1..long
        }

        fun read(json: JSONObject): ContactForm {
            fun line(name: String) = json.optString(name).replace(Regex("\\s+"), " ").trim().take(MAX_LINE)
            fun ways(name: String): List<Way> {
                val a = json.optJSONArray(name) ?: return emptyList()
                return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { way ->
                    Way(
                        way.optLong("id", -1).takeIf { it >= 0 }, way.optString("value").trim().take(MAX_LINE),
                        way.optString("type").ifEmpty { null },
                    )
                }.filter { it.value.isNotEmpty() }.distinctBy { it.id to it.value }.take(MAX_EACH)
            }
            return ContactForm(
                line("first"), line("middle"), line("last"), line("company"), ways("numbers"), ways("emails"),
                json.optString("street").trim().take(MAX_LINE), line("city"), line("region"), line("postcode"), line("country"),
                if (json.has("birthday")) line("birthday") else null, json.optString("note").trim().take(MAX_NOTE),
            )
        }

        /** What the form is filled with: [rows] as the page takes them. [named] puts words to a type the form has no choice for. */
        fun show(rows: List<ContactRow>, named: (ContactRow) -> String): JSONObject {
            fun first(mime: String, which: (ContactRow) -> Boolean = { true }) =
                rows.firstOrNull { it.mime == mime && which(it) }?.values.orEmpty()
            fun ways(mime: String, value: String, type: String, types: Map<String, Int>) = JSONArray().apply {
                rows.filter { it.mime == mime && !it.values[value].isNullOrBlank() }.forEach { row ->
                    val known = types.entries.firstOrNull { it.value.toString() == row.values[type] }?.key
                    put(JSONObject().put("id", row.id).put("value", row.values[value]).apply {
                        if (known != null) put("type", known) else put("named", named(row))
                    })
                }
            }
            val name = first(StructuredName.CONTENT_ITEM_TYPE)
            val home = first(StructuredPostal.CONTENT_ITEM_TYPE)
            val day = first(Event.CONTENT_ITEM_TYPE, ::isBirthday)[Event.START_DATE].orEmpty()
            return JSONObject()
                .put("first", name[StructuredName.GIVEN_NAME].orEmpty())
                .put("middle", name[StructuredName.MIDDLE_NAME].orEmpty())
                .put("last", name[StructuredName.FAMILY_NAME].orEmpty())
                .put("company", first(Organization.CONTENT_ITEM_TYPE)[Organization.COMPANY].orEmpty())
                .put("numbers", ways(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER, Phone.TYPE, PHONE_TYPES))
                .put("emails", ways(Email.CONTENT_ITEM_TYPE, Email.ADDRESS, Email.TYPE, EMAIL_TYPES))
                .put("street", home[StructuredPostal.STREET].orEmpty())
                .put("city", home[StructuredPostal.CITY].orEmpty())
                .put("region", home[StructuredPostal.REGION].orEmpty())
                .put("postcode", home[StructuredPostal.POSTCODE].orEmpty())
                .put("country", home[StructuredPostal.COUNTRY].orEmpty())
                .put("note", first(Note.CONTENT_ITEM_TYPE)[Note.NOTE].orEmpty())
                // One written some other way is shown, and left as it is.
                .put(if (day.isEmpty() || isDay(day)) "birthday" else "birthdayWritten", day)
        }
    }
}
