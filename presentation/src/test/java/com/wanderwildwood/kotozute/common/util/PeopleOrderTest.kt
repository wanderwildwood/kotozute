package com.wanderwildwood.kotozute.common.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PeopleOrderTest {

    private fun order(vararg people: Pair<String?, String>) =
        PeopleOrder.sorted(people.toList(), { it.first }, { it.second }).map { it.first?.ifBlank { null } ?: it.second }

    @Test
    fun `people are listed by first name`() {
        assertEquals(
            listOf("Ada Whitlock", "June Abbott", "Tomas Reyes"),
            order("Tomas Reyes" to "1", "Ada Whitlock" to "3", "June Abbott" to "2")
        )
    }

    @Test
    fun `capitals and accents do not move anybody`() {
        assertEquals(
            listOf("ada", "Édith", "Edwin", "Tomas"),
            order("Tomas" to "1", "Edwin" to "2", "Édith" to "3", "ada" to "4")
        )
    }

    @Test
    fun `numbers without a name follow the names, lowest first`() {
        assertEquals(
            listOf("Tomas Reyes", "555-010-0102", "555-010-0110", "+44 20 7946 0000"),
            order(
                null to "+44 20 7946 0000", " " to "555-010-0110", "Tomas Reyes" to "555-010-0199",
                null to "555-010-0102"
            )
        )
    }

    @Test
    fun `an address that is no number comes last`() {
        assertEquals(
            listOf("Ada", "555-010-0102", "news5@example.org"),
            order(null to "news5@example.org", null to "555-010-0102", "Ada" to "9")
        )
    }

    @Test
    fun `two people with one name are ordered by number, and both stay`() {
        assertEquals(
            listOf("1", "2"),
            PeopleOrder.sorted(listOf("Ada" to "2", "Ada" to "1"), { it.first }, { it.second }).map { it.second }
        )
    }

    @Test
    fun `a Signal group lists its names first and its numbers after`() {
        assertEquals(
            listOf("ada", "Tomas Reyes", "+1 555-010-0102", "+1 555-010-0110"),
            PeopleOrder.shownNames(listOf("+1 555-010-0110", "Tomas Reyes", "+1 555-010-0102", "ada"))
        )
    }
}
