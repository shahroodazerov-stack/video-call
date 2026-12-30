package com.aether.core.designsystem.avatar

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import java.text.BreakIterator
import java.util.Locale

/** Deterministic look of somebody without a picture: their initial and a pigment. */
object Monogram {
    private const val FNV_OFFSET = 0x811C9DC5.toInt()
    private const val FNV_PRIME = 0x01000193
    private const val ZWNJ = "\u200C"
    const val UNKNOWN = "?"

    /** Paper white of every letter; it clears WCAG AA on all [pigments]. */
    val Ink = Color(0xFFF6F1E8)

    /** A colour a carpet or a manuscript was dyed with, and where the film above it starts its pattern. */
    @Immutable
    data class Pigment(val ground: Color, val lit: Color, val seed: Float = 0f)

    /** Madder, verdigris, walnut, lapis, brick, olive, aubergine, slate, indigo and saffron wood. */
    val pigments: List<Pigment> = listOf(
        Pigment(Color(0xFF2A0E17), Color(0xFF6A2438)),
        Pigment(Color(0xFF0C2126), Color(0xFF1F515A)),
        Pigment(Color(0xFF26200C), Color(0xFF5F4E1F)),
        Pigment(Color(0xFF10152E), Color(0xFF2E3A72)),
        Pigment(Color(0xFF2C1209), Color(0xFF74341F)),
        Pigment(Color(0xFF172312), Color(0xFF3F5736)),
        Pigment(Color(0xFF1D0F28), Color(0xFF502D66)),
        Pigment(Color(0xFF201F1D), Color(0xFF575651)),
        Pigment(Color(0xFF0A1C33), Color(0xFF1E4675)),
        Pigment(Color(0xFF31180A), Color(0xFF7A4218)),
    )

    /**
     * Up to two user-perceived characters (grapheme clusters): first of the first word and first of the last word.
     * Emoji and combining sequences stay intact; Arabic initials are separated by a ZWNJ so they render isolated.
     */
    fun initials(displayName: String, locale: Locale = Locale.getDefault()): String {
        val words = displayName.trim().split(Regex("\\s+")).mapNotNull { firstMeaningfulGrapheme(it) }
        if (words.isEmpty()) return UNKNOWN
        val first = words.first().uppercase(locale)
        if (words.size == 1) return first
        val last = words.last().uppercase(locale)
        val separator = if (isArabicScript(first) && isArabicScript(last)) ZWNJ else ""
        return first + separator + last
    }

    /** The single letter shown inside an avatar bubble. */
    fun letter(displayName: String, locale: Locale = Locale.getDefault()): String =
        displayName.trim().split(Regex("\\s+")).firstNotNullOfOrNull { firstMeaningfulGrapheme(it) }?.uppercase(locale) ?: UNKNOWN

    private fun firstMeaningfulGrapheme(word: String): String? {
        if (word.isEmpty()) return null
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(word)
        var start = iterator.first()
        var end = iterator.next()
        var fallback: String? = null
        while (end != BreakIterator.DONE) {
            val grapheme = word.substring(start, end)
            val cp = grapheme.codePointAt(0)
            if (Character.isLetterOrDigit(cp)) return grapheme
            if (fallback == null && !isPunctuationOrSymbolAscii(cp)) fallback = grapheme
            start = end
            end = iterator.next()
        }
        return fallback
    }

    private fun isPunctuationOrSymbolAscii(cp: Int): Boolean = cp < 0x80 && !Character.isLetterOrDigit(cp)

    private fun isArabicScript(text: String): Boolean =
        Character.UnicodeScript.of(text.codePointAt(0)) == Character.UnicodeScript.ARABIC

    /** 32-bit FNV-1a over UTF-8; stable across processes, devices and app versions. */
    fun stableHash(seed: String): Int {
        var hash = FNV_OFFSET
        seed.toByteArray(Charsets.UTF_8).forEach { byte ->
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= FNV_PRIME
        }
        return hash
    }

    /** The pigment of [seed] (use a stable user id, never the editable display name). */
    fun pigmentFor(seed: String): Pigment {
        val hash = stableHash(seed)
        val phase = Math.floorMod(hash ushr PHASE_SHIFT, PHASES)
        return pigments[Math.floorMod(hash, pigments.size)].copy(seed = phase * PHASE_STEP)
    }

    /** Few distinct patterns, so software renders of the film are shared between people. */
    private const val PHASES = 6
    private const val PHASE_STEP = 1.37f
    private const val PHASE_SHIFT = 8
}
