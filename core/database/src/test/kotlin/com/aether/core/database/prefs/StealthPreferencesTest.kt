package com.aether.core.database.prefs

import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StealthPreferencesTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `repository persists stealth flags, blackout preset, and bridge uris`() = runTest {
        val store = JsonPreferencesStore.create(
            file = { File(dir, StealthPreferencesRepository.FILE_NAME) },
            serializer = StealthPreferences.serializer(),
            defaultValue = StealthPreferencesRepository.DEFAULT,
            scope = backgroundScope,
            tag = StealthPreferencesRepository.TAG,
            sanitize = StealthPreferencesRepository.sanitize,
        )
        val repo = StealthPreferencesRepository(store)
        assertEquals(StealthPreferencesRepository.DEFAULT, repo.preferences.first())

        repo.setStealthEnabled(true)
        assertTrue(repo.preferences.first().stealthEnabled)

        repo.setForegroundKeepalive(true)
        assertTrue(repo.preferences.first().foregroundKeepalive)

        repo.setUnauthenticatedSealedSender(false)
        assertFalse(repo.preferences.first().unauthenticatedSealedSender)

        repo.setStealthEnabled(false)
        repo.setForegroundKeepalive(false)
        repo.setIranBlackoutMode(true)
        val blackout = repo.preferences.first()
        assertTrue(blackout.iranBlackoutMode)
        assertTrue(blackout.stealthEnabled)
        assertTrue(blackout.foregroundKeepalive)

        val uri1 = "aether-bridge://v1/aaa"
        val uri2 = "aether-bridge://v1/bbb"
        repo.addBridgeUri("   ")
        repo.addBridgeUri(uri1)
        repo.addBridgeUri(uri2)
        assertEquals(listOf(uri1, uri2), repo.preferences.first().bridgeUris)

        repo.removeBridgeUri(uri1)
        assertEquals(listOf(uri2), repo.preferences.first().bridgeUris)

        repo.replaceBridgeUris(listOf(uri1, "invalid://ignored", uri1, uri2))
        assertEquals(listOf(uri1, uri2), repo.preferences.first().bridgeUris)
    }
}
