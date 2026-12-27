package com.aether.feature.home.search

import java.text.Normalizer

/**
 * Matches names the way people type them: any word of the name may start with the query, ignoring case and accents
 * in every script. SQLite's `LIKE` only folds ASCII letters, so this runs on the loaded names instead.
 */
internal class NameMatcher(query: String) {
    private val needle = fold(query.trim())

    fun matches(name: String?): Boolean {
        if (needle.isEmpty() || name == null) return false
        val folded = fold(name)
        return folded.startsWith(needle) ||
            folded.indices.any { folded[it].isWhitespace() && folded.startsWith(needle, it + 1) }
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").lowercase()

    private companion object {
        val MARKS = Regex("\\p{Mn}+")
    }
}
