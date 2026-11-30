package com.wanderwildwood.kotozute.signalstore

import com.google.i18n.phonenumbers.PhoneNumberUtil

/**
 * A phone number as somebody types it, made into the E.164 form registration sends.
 *
 * Registration works with any number that can get a text or a call -- it does not have to be
 * the SIM's -- and the screen used to take only a number already in E.164, refusing
 * `+1 555 010 0123` for its spaces. This tidies what people actually type, and no more:
 *
 * - spaces, dashes, dots and brackets go;
 * - a leading `00` is the international prefix, so it becomes `+`;
 * - a number with no `+` is read as a number in [region], the SIM's or the network's country,
 *   with libphonenumber (which the Signal library already brings), and **said back** for a
 *   second tap before anything is sent: a country guessed wrong texts a code to a stranger.
 *   With no country known, it asks for the country code instead of guessing.
 *
 * What comes out still goes through [E164Numbers] in the registrar; this only shapes it.
 */
object TypedNumber {

    sealed class Result {
        /** Nothing typed. */
        object Empty : Result()

        /**
         * The number to register. [guessedCountry] when the country code came from [region]
         * rather than from what was typed, which the screen shows back before using it.
         */
        data class Number(val e164: String, val guessedCountry: Boolean) : Result()

        /** No `+`, and no country known (or the number does not read as one there). */
        object NeedsCountryCode : Result()
    }

    /**
     * @param typed what is in the field.
     * @param region a two-letter country code, from the SIM or the network, or null.
     */
    fun normalize(typed: String, region: String?): Result {
        val bare = typed.filterNot { it.isWhitespace() || it in DROPPED }
        if (bare.isEmpty()) return Result.Empty

        val international = when {
            bare.startsWith("+") -> bare
            bare.startsWith("00") -> "+" + bare.removePrefix("00")
            else -> null
        }
        if (international != null) {
            // Anything else left in it is not tidied away: the registrar refuses it, which is
            // better than a number made up out of a typo.
            return Result.Number(international, guessedCountry = false)
        }

        val country = region?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
            ?: return Result.NeedsCountryCode
        if (!bare.all { it.isDigit() }) return Result.NeedsCountryCode
        val util = PhoneNumberUtil.getInstance()
        val parsed = runCatching { util.parse(bare, country) }.getOrNull()
            ?: return Result.NeedsCountryCode
        if (!util.isPossibleNumber(parsed)) return Result.NeedsCountryCode
        return Result.Number(util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164), guessedCountry = true)
    }

    /** Dashes of every kind, dots, brackets and the invisible marks a paste can carry. */
    private val DROPPED = setOf(
        '-', '‐', '‑', '‒', '–', '—', '−',
        '.', '(', ')', '[', ']',
        '‎', '‏', '‪', '‬'
    )
}
