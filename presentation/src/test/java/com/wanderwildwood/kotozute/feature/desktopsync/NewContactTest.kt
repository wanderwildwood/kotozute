package com.wanderwildwood.kotozute.feature.desktopsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where "Add to contacts" in the browser puts somebody, and what it takes. */
class NewContactTest {

    private val dav = ContactBook("Family", "at.bitfire.davdroid.address_book")
    private val messenger = ContactBook("Chat", "com.example.messenger")
    private val local = ContactBook("Phone", "com.mudita.local")
    private val phone = ContactBook(null, null)
    private val syncing = setOf("at.bitfire.davdroid.address_book")

    @Test
    fun `the book that syncs wins, however many the phone holds`() =
        assertEquals(dav, bookForNewContact(mapOf(phone to 300, dav to 5, messenger to 900), syncing))

    @Test
    fun `a messenger's list is never written to`() {
        assertEquals(local, bookForNewContact(mapOf(messenger to 900, local to 2), syncing))
        assertEquals(phone, bookForNewContact(mapOf(messenger to 900), syncing))
        assertEquals(phone, bookForNewContact(emptyMap(), syncing))
    }

    @Test
    fun `a book that may only be read is passed over`() =
        assertEquals(phone, bookForNewContact(mapOf(dav to 50, phone to 1), syncing) { it == dav })

    @Test
    fun `a contact needs a name and something to reach it by`() {
        assertNull(NewContact.of("  ", listOf("+1 555 010 0199")))
        assertNull(NewContact.of("Ada Whitlock", listOf("none")))
        val ada = NewContact.of(" Ada \n Whitlock ", listOf(" +1 555 010 0199 ", "+1 555 010 0199"))!!
        assertEquals("Ada Whitlock", ada.name)
        assertEquals(listOf("+1 555 010 0199"), ada.numbers)
    }

    @Test
    fun `only a person's number is offered`() {
        assertTrue(isPersonsNumber("+1 (555) 010-0199"))
        assertFalse(isPersonsNumber("72727"))
        assertFalse(isPersonsNumber("PARCELS"))
        assertFalse(isPersonsNumber("ada1234567@example.com"))
    }

    @Test
    fun `a card gives its name, numbers and addresses`() {
        val card = readCard(
            "BEGIN:VCARD\r\nVERSION:3.0\r\nN:Whitlock;Ada;;;\r\nFN:Ada Whitlock\r\n" +
                "TEL;TYPE=CELL:+1 555 010 0199\r\nEMAIL:ada@example.com\r\nEND:VCARD\r\n"
        )!!
        assertEquals("Ada Whitlock", card.name)
        assertEquals(listOf("+1 555 010 0199"), card.numbers)
        assertEquals(listOf("ada@example.com"), card.emails)
        assertNull(readCard("not a card"))
    }
}
