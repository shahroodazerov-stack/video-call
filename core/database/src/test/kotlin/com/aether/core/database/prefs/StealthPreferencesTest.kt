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
        val defaults = repo.preferences.first()
        assertEquals(StealthPreferencesRepository.DEFAULT, defaults)
        assertTrue(defaults.stealthEnabled)
        assertTrue(defaults.iranBlackoutMode)
        assertTrue(defaults.foregroundKeepalive)
        assertTrue(defaults.unauthenticatedSealedSender)
        assertTrue(defaults.constantCadenceCover)
        assertTrue(defaults.preferTalkingHeadVideo)

        repo.setStealthEnabled(false)
        assertFalse(repo.preferences.first().stealthEnabled)
        repo.setStealthEnabled(true)
        assertTrue(repo.preferences.first().stealthEnabled)

        repo.setForegroundKeepalive(false)
        assertFalse(repo.preferences.first().foregroundKeepalive)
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

        repo.replaceBridgeUriListTest(uri1, uri2)
        assertEquals(listOf(uri1, uri2), repo.preferences.first().bridgeUris)

        assertEquals(EcoMode.AUTO, repo.preferences.first().ecoMode)
        repo.setEcoMode(EcoMode.ON)
        assertEquals(EcoMode.ON, repo.preferences.first().ecoMode)
        repo.setEcoMode(EcoMode.OFF)
        assertEquals(EcoMode.OFF, repo.preferences.first().ecoMode)
    }

    private suspend fun StealthPreferencesRepository.replaceBridgeUriListTest(uri1: String, uri2: String) {
        replaceBridgeUris(listOf(uri1, "invalid://ignored", uri1, uri2))
    }

    @Test
    fun `eco mode policy resolves auto on and off deterministically`() {
        assertFalse(EcoModePolicy.isEcoActive(EcoMode.AUTO, isLowRamDevice = false, isPowerSaveMode = false, stealthOrBlackout = false))
        assertTrue(EcoModePolicy.isEcoActive(EcoMode.AUTO, isLowRamDevice = true, isPowerSaveMode = false, stealthOrBlackout = false))
        assertTrue(EcoModePolicy.isEcoActive(EcoMode.AUTO, isLowRamDevice = false, isPowerSaveMode = true, stealthOrBlackout = false))
        assertFalse(EcoModePolicy.isEcoActive(EcoMode.AUTO, isLowRamDevice = false, isPowerSaveMode = false, stealthOrBlackout = true))
        assertTrue(EcoModePolicy.isEcoActive(EcoMode.ON, isLowRamDevice = false, isPowerSaveMode = false, stealthOrBlackout = false))
        assertFalse(EcoModePolicy.isEcoActive(EcoMode.OFF, isLowRamDevice = true, isPowerSaveMode = true, stealthOrBlackout = true))
    }
}
