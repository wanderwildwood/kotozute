package com.wanderwildwood.kotozute.common.util

import java.text.Collator

/**
 * The order people are listed in: by name, first name first as contacts are written, whatever the capitals or accents.
 * Those known only by a number come after them, lowest number first, and an address that is no number comes last.
 */
object PeopleOrder {

    /**
     * @param name the person's saved name, or null or blank when there is none.
     * @param number the number or address as it is shown.
     */
    fun <T> sorted(people: Iterable<T>, name: (T) -> String?, number: (T) -> String): List<T> {
        val words = Collator.getInstance().apply { strength = Collator.SECONDARY }
        return people
            .map { Entry(it, name(it)?.trim().orEmpty(), number(it)) }
            .sortedWith(
                compareBy<Entry<T>> { it.group }
                    .then { a, b -> words.compare(a.name, b.name) }
                    // Digits of the same length compare as the numbers they are
                    .thenBy { it.digits.length }
                    .thenBy { it.digits }
                    .thenBy { it.number }
            )
            .map { it.person }
    }

    /** The same order for names as a Signal group shows them, where somebody without a name is there by number. */
    fun shownNames(names: Iterable<String>): List<String> =
        sorted(names, { shown -> shown.takeIf { it.any(Char::isLetter) || it.none(Char::isDigit) } }, { it })

    private class Entry<T>(val person: T, val name: String, val number: String) {
        private val isNumber = number.any(Char::isDigit) && number.none(Char::isLetter)
        val digits = if (isNumber) number.filter(Char::isDigit) else ""
        val group = when {
            name.isNotEmpty() -> 0
            isNumber -> 1
            else -> 2
        }
    }
}
