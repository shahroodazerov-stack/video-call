package com.aether.core.database.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class SecurityPreferencesTest {
    @TempDir
    lateinit var dir: File

    private fun TestScope.repository(file: File = File(dir, SecurityPreferencesRepository.FILE_NAME)) = SecurityPreferencesRepository(
        JsonPreferencesStore.create(
            file = { file },
            serializer = SecurityPreferences.serializer(),
            defaultValue = SecurityPreferencesRepository.DEFAULT,
            scope = backgroundScope,
            tag = SecurityPreferencesRepository.TAG,
        ),
    )

    @Test
    fun `defaults are protective and every toggle persists`() = runTest(UnconfinedTestDispatcher()) {
        val repo = repository()
        assertEquals(SecurityPreferences(true, true, true, incognitoKeyboard = false), repo.preferences.first())
        assertTrue(repo.safetyNumberChangeAlerts.first())
        assertFalse(repo.incognitoKeyboard.first())

        repo.setSafetyNumberChangeAlerts(false)
        repo.setBlockSendOnVerifiedChange(false)
        repo.setTwoStepPinReminders(false)
        repo.setIncognitoKeyboard(true)
        assertEquals(SecurityPreferences(false, false, false, incognitoKeyboard = true), repo.preferences.first())
        assertTrue(repo.incognitoKeyboard.first())
        assertFalse(repo.safetyNumberChangeAlerts.first())
        assertTrue(File(dir, SecurityPreferencesRepository.FILE_NAME).readText().contains("false"))
    }

    @Test
    fun `the context factory stores under files datastore`() = runTest(UnconfinedTestDispatcher()) {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.filesDir } returns dir
        val store = JsonPreferencesStore.create(
            context = context,
            fileName = "sec.json",
            serializer = SecurityPreferences.serializer(),
            defaultValue = SecurityPreferences(),
            scope = backgroundScope,
            tag = "test",
        )
        store.update { it.copy(twoStepPinReminders = false) }
        assertTrue(File(dir, "datastore/sec.json").exists())
        assertFalse(store.data.first().twoStepPinReminders)
    }

    @Test
    fun `unreadable stores fall back to defaults and other errors propagate`() = runTest {
        val broken = object : DataStore<SecurityPreferences> {
            var error: Throwable = IOException("disk")
            override val data: Flow<SecurityPreferences> = flow { throw error }

            override suspend fun updateData(
                transform: suspend (t: SecurityPreferences) -> SecurityPreferences,
            ) = transform(SecurityPreferences())
        }
        val store = JsonPreferencesStore(broken, SecurityPreferences(), { it }, "test")
        assertEquals(listOf(SecurityPreferences()), store.data.toList())
        assertEquals(SecurityPreferences(false, true, true), store.update { it.copy(safetyNumberChangeAlerts = false) })
        broken.error = IllegalStateException("bug")
        assertThrows<IllegalStateException> { store.data.first() }
    }
}
