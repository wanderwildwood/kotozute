package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.signalstore.TypedNumber.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A number as people type it, made into what registration sends.
 *
 * The numbers are from ranges kept for fiction -- 555 010 xxxx for the US, Ofcom's
 * 020 7946 0xxx for the UK -- since this is a public repository.
 */
class TypedNumberTest {

    private fun number(e164: String, guessed: Boolean = false) = Result.Number(e164, guessed)

    @Test
    fun `spaces, dashes, dots and brackets go`() {
        assertEquals(number("+15550100123"), TypedNumber.normalize("+1 (555) 010-0123", null))
        assertEquals(number("+15550100123"), TypedNumber.normalize("+1.555.010.0123", null))
        assertEquals(number("+442079460958"), TypedNumber.normalize(" +44 20 7946 0958 ", "US"))
        // The dashes a phone keyboard or a paste brings, not only the ASCII one.
        assertEquals(number("+15550100123"), TypedNumber.normalize("+1‑555–010—0123", null))
    }

    @Test
    fun `a leading 00 is the international prefix`() {
        assertEquals(number("+442079460958"), TypedNumber.normalize("0044 20 7946 0958", null))
    }

    @Test
    fun `a number with a plus is never read with this phone's country`() {
        // Typed in full, the SIM's country has nothing to add.
        assertEquals(number("+15550100123"), TypedNumber.normalize("+15550100123", "GB"))
    }

    @Test
    fun `a number without a plus is read in this phone's country, and marked as guessed`() {
        assertEquals(number("+15550100123", guessed = true), TypedNumber.normalize("(555) 010-0123", "us"))
        // The UK's trunk 0 is dropped, as it is when dialling from abroad.
        assertEquals(number("+442079460958", guessed = true), TypedNumber.normalize("020 7946 0958", "GB"))
    }

    @Test
    fun `without a plus and without a country it asks rather than guessing`() {
        assertEquals(Result.NeedsCountryCode, TypedNumber.normalize("555 010 0123", null))
        assertEquals(Result.NeedsCountryCode, TypedNumber.normalize("555 010 0123", ""))
        assertEquals(Result.NeedsCountryCode, TypedNumber.normalize("555 010 0123", "not a country"))
    }

    @Test
    fun `something that is not a number in that country asks too`() {
        assertEquals(Result.NeedsCountryCode, TypedNumber.normalize("12", "US"))
        assertEquals(Result.NeedsCountryCode, TypedNumber.normalize("555 010 O123", "US"))
    }

    @Test
    fun `nothing typed is nothing`() {
        assertEquals(Result.Empty, TypedNumber.normalize("", "US"))
        assertEquals(Result.Empty, TypedNumber.normalize(" - ", "US"))
    }

    @Test
    fun `what comes out is the shape the registrar checks`() {
        listOf(
            TypedNumber.normalize("+1 (555) 010-0123", null),
            TypedNumber.normalize("0044 20 7946 0958", null),
            TypedNumber.normalize("020 7946 0958", "GB")
        ).forEach { result ->
            assertTrue("$result", result is Result.Number && E164Numbers.matchesGenericShape(result.e164))
        }
    }

    @Test
    fun `letters left in a number with a plus are left for the registrar to refuse`() {
        // Not tidied into a different number: the registrar's own check says no.
        val result = TypedNumber.normalize("+1 555 O10 0123", null)
        assertTrue(result is Result.Number && !E164Numbers.matchesGenericShape(result.e164))
    }
}
