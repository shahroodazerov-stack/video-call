package com.aether.feature.chat.conversation

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CheckInReviewTest {
    private val at = Instant.parse("2026-12-31T23:30:00.523Z")
    private val format = "%1\$s (%2\$s)"

    @Test
    fun v1IdentifiersRemainStableAndUnknownValuesHaveNoReplacement() {
        val names = listOf("SELF", "FAMILY", "REPLY", "SILENT", "HELP", "LATER")
        names.forEachIndexed { index, name ->
            assertEquals(name, CheckIn.resolve(1, index + 1)?.name)
            assertNull(CheckIn.resolve(2, index + 1))
        }
        assertNull(CheckIn.resolve(1, 0))
        assertNull(CheckIn.resolve(1, 99))
    }

    @Test
    fun originalWordsAndTimeAreFrozenAtSelectionAcrossMidnight() {
        for (phrase in CheckIn.entries) {
            for (words in listOf("I can’t talk now.", "الان نمی‌توانم صحبت کنم.")) {
                val suffix = if (phrase == CheckIn.LATER) "\n۱ ساعت بعد ← 2027-01-01T00:30:00Z" else ""
                assertEquals("$words (2026-12-31T23:30:00Z)$suffix", phrase.review(words, at, format))
            }
        }
    }
}
