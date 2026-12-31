package com.wanderwildwood.kotozute.feature.desktopsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the browser's contact form does to the lines the phone holds. */
class ContactFormTest {

    private val name = "vnd.android.cursor.item/name"
    private val phone = "vnd.android.cursor.item/phone_v2"
    private val email = "vnd.android.cursor.item/email_v2"
    private val org = "vnd.android.cursor.item/organization"
    private val event = "vnd.android.cursor.item/contact_event"

    private val rows = listOf(
        ContactRow(1, name, mapOf("data1" to "Ada May Whitlock", "data2" to "Ada", "data3" to "Whitlock", "data5" to "May")),
        ContactRow(2, phone, mapOf("data1" to "+1 555 010 0199", "data2" to "2")),
        ContactRow(3, phone, mapOf("data1" to "+1 555 010 0142", "data2" to "12")),
        ContactRow(4, org, mapOf("data1" to "Reyes Plumbing", "data4" to "Plumber")),
        ContactRow(5, event, mapOf("data1" to "2001-06-02", "data2" to "1")),
        ContactRow(6, event, mapOf("data1" to "--05-14", "data2" to "3")),
    )
    private val same = ContactForm(
        first = "Ada", middle = "May", last = "Whitlock", company = "Reyes Plumbing",
        numbers = listOf(Way(2, "+1 555 010 0199", "mobile"), Way(3, "+1 555 010 0142")), birthday = "--05-14",
    )

    @Test
    fun `a form nobody touched changes nothing`() = assertEquals(emptyList<ContactChange>(), same.changes(rows))

    @Test
    fun `only the line that was changed is written`() {
        assertEquals(
            listOf(ContactChange.Update(1, mapOf("data2" to "Ada", "data5" to "May", "data3" to "Reyes"))),
            same.copy(last = "Reyes").changes(rows)
        )
        assertEquals(
            listOf(ContactChange.Update(3, mapOf("data1" to "+1 555 010 0143"))),
            same.copy(numbers = listOf(same.numbers[0], Way(3, "+1 555 010 0143"))).changes(rows)
        )
        assertEquals(
            listOf(ContactChange.Update(3, mapOf("data2" to "1", "data3" to null))),
            same.copy(numbers = listOf(same.numbers[0], Way(3, "+1 555 010 0142", "home"))).changes(rows)
        )
    }

    @Test
    fun `an emptied line goes, and one with more in it than the form shows does not`() {
        assertEquals(listOf(ContactChange.Remove(3)), same.copy(numbers = same.numbers.take(1)).changes(rows))
        assertEquals(listOf(ContactChange.Update(4, mapOf("data1" to null))), same.copy(company = "").changes(rows))
        assertEquals(listOf(ContactChange.Remove(6)), same.copy(birthday = "").changes(rows))
        assertEquals(emptyList<ContactChange>(), same.copy(birthday = null).changes(rows))
    }

    @Test
    fun `somebody new gets each part in its own place`() {
        val made = ContactForm(
            first = "Tomas", last = "Reyes", numbers = listOf(Way(null, "+1 555 010 0142", "work")),
            emails = listOf(Way(null, "tomas@example.com")),
        ).changes(emptyList())
        assertEquals(
            listOf(
                ContactChange.Add(name, mapOf("data2" to "Tomas", "data3" to "Reyes")),
                ContactChange.Add(phone, mapOf("data1" to "+1 555 010 0142", "data2" to "3")),
                ContactChange.Add(email, mapOf("data1" to "tomas@example.com", "data2" to "1")),
            ), made
        )
    }

    @Test
    fun `what cannot be saved is said`() {
        assertNotNull(ContactForm(first = " ").problem())
        assertNull(ContactForm(company = "Reyes Plumbing").problem())
        assertNotNull(ContactForm(first = "Ada", numbers = listOf(Way(null, "none"))).problem())
        assertNull(ContactForm(first = "Ada", numbers = listOf(Way(3, "none"))).problem())
        assertNotNull(ContactForm(first = "Ada", emails = listOf(Way(null, "ada"))).problem())
        assertNotNull(ContactForm(first = "Ada", birthday = "1990--5").problem())
    }

    @Test
    fun `a day is one in the calendar, with or without its year`() {
        listOf("1990-05-14", "--05-14", "--02-29", "2000-02-29").forEach { assertTrue(it, ContactForm.isDay(it)) }
        listOf("1990-13-01", "2001-02-29", "--04-31", "05-14", "", "--5-14").forEach { assertFalse(it, ContactForm.isDay(it)) }
    }
}
