package com.aether.feature.auth.phone

import androidx.compose.runtime.Immutable
import io.michaelrocks.libphonenumber.android.NumberParseException
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/** A dialable country/region with its ITU calling code (e.g. `GB`, "United Kingdom", 44). */
@Immutable
data class Country(val regionCode: String, val name: String, val callingCode: Int) {
    /** Regional-indicator flag emoji (`GB` → 🇬🇧). */
    val flag: String
        get() = regionCode.uppercase(Locale.ROOT).map { Character.toChars(REGIONAL_INDICATOR_A + (it - 'A')) }
            .joinToString("") { String(it) }

    val dialPrefix: String get() = "+$callingCode"

    private companion object {
        const val REGIONAL_INDICATOR_A = 0x1F1E6
    }
}

/**
 * libphonenumber-backed number handling for the sign-up flow: the country list, as-you-type formatting and strict
 * E.164 validation (only numbers libphonenumber considers *valid* for the chosen region are sent to the gateway).
 * The metadata is read lazily from assets on first use per region; call from a background dispatcher.
 */
class PhoneNumbers(private val util: PhoneNumberUtil) {
    /** Every supported region, localized and sorted alphabetically for [locale]. */
    fun countries(locale: Locale): List<Country> {
        val collator = Collator.getInstance(locale)
        return util.supportedRegions
            .map { Country(it, Locale("", it).getDisplayCountry(locale).ifBlank { it }, util.getCountryCodeForRegion(it)) }
            .sortedWith { a, b -> collator.compare(a.name, b.name) }
    }

    /** Formats the digits typed so far the way the region writes national numbers ("020 7946 0958"). */
    fun formatAsYouType(regionCode: String, input: String): String {
        val formatter = util.getAsYouTypeFormatter(regionCode)
        var formatted = ""
        input.filter(Char::isDigit).forEach { formatted = formatter.inputDigit(it) }
        return formatted
    }

    /** The E.164 form (`+442079460958`) when [input] is a valid number for [regionCode], else `null`. */
    fun toE164(regionCode: String, input: String): String? {
        val digits = input.filter { it.isDigit() || it == '+' }
        if (digits.count(Char::isDigit) < MIN_DIGITS) return null
        return try {
            val number = util.parse(digits, regionCode)
            if (util.isValidNumber(number)) util.format(number, PhoneNumberUtil.PhoneNumberFormat.E164) else null
        } catch (_: NumberParseException) {
            null
        }
    }

    /** The region a valid [e164] number belongs to and its national digits. */
    fun split(e164: String): Pair<String, String>? = try {
        val number = util.parse(e164, null)
        util.getRegionCodeForNumber(number)?.let { it to util.getNationalSignificantNumber(number) }
    } catch (_: NumberParseException) {
        null
    }

    /** International display form of a stored E.164 number ("+44 20 7946 0958"). */
    fun formatInternational(e164: String): String = try {
        util.format(util.parse(e164, null), PhoneNumberUtil.PhoneNumberFormat.INTERNATIONAL)
    } catch (_: NumberParseException) {
        e164
    }

    private companion object {
        const val MIN_DIGITS = 4
    }
}

/** Search for the country picker: matches localized names (case and accent insensitive), "+44"/"44" and "GB". */
object CountrySearch {
    fun filter(countries: List<Country>, query: String): List<Country> {
        val q = query.trim()
        if (q.isEmpty()) return countries
        val code = q.removePrefix("+")
        if (code.isNotEmpty() && code.all(Char::isDigit)) return countries.filter { it.callingCode.toString().startsWith(code) }
        val folded = fold(q)
        val (prefix, rest) = countries.filter { fold(it.name).contains(folded) || it.regionCode.equals(q, ignoreCase = true) }
            .partition { fold(it.name).startsWith(folded) || it.regionCode.equals(q, ignoreCase = true) }
        return prefix + rest
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(DIACRITICS, "").lowercase(Locale.ROOT)

    private val DIACRITICS = Regex("\\p{Mn}+")
}
