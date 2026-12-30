package com.aether.core.database.prefs

import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LanguagePreferencesTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `tags resolve by language subtag`() {
        assertEquals(AppLanguage.Persian, AppLanguage.fromTag("fa"))
        assertEquals(AppLanguage.Persian, AppLanguage.fromTag("fa-IR"))
        assertEquals(AppLanguage.Persian, AppLanguage.fromTag("FA_AF"))
        assertNull(AppLanguage.fromTag("en"))
        assertNull(AppLanguage.fromTag(null))
        assertTrue(AppLanguage.Persian.isRtl)
    }

    @Test
    fun `unsupported stored tags fall back to Persian`() = runTest {
        val repo = LanguagePreferencesRepository(
            JsonPreferencesStore.create(
                file = { File(dir, "l.json") },
                serializer = LanguagePreferences.serializer(),
                defaultValue = LanguagePreferencesRepository.DEFAULT,
                scope = backgroundScope,
                tag = "t",
                sanitize = LanguagePreferencesRepository.sanitize,
            ),
        )
        assertEquals(AppLanguage.Persian, repo.language.first())
        repo.setLanguage(AppLanguage.Persian)
        assertEquals("fa", repo.preferences.first().appLanguageTag)
        assertEquals(LanguagePreferences("fa"), LanguagePreferences("xx-YY").sanitized())
    }
}
