package com.aether.feature.settings.stealth

import com.aether.core.common.time.Clock
import com.aether.core.database.prefs.EcoMode
import com.aether.core.database.prefs.JsonPreferencesStore
import com.aether.core.database.prefs.StealthPreferences
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.network.stealth.BridgeDescriptor
import com.aether.core.network.stealth.BridgeMode
import com.aether.core.network.stealth.BridgePool
import com.aether.feature.settings.testing.MainDispatcherExtension
import java.io.File
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir

@ExtendWith(MainDispatcherExtension::class)
class StealthBridgesViewModelTest {
    private class FakeClock(var now: Long = 1_750_000_000_000L) : Clock {
        override fun nowMillis(): Long = now
        override fun monotonicNanos(): Long = now * 1_000_000L
    }

    @Test
    fun importsPersistsAndRemovesBridgeAndAppliesIranBlackoutPreset(@TempDir dir: File) = runTest {
        val clock = FakeClock()
        val pool = BridgePool(clock)
        val prefs = StealthPreferencesRepository(
            JsonPreferencesStore.create(
                file = { File(dir, "stealth.json") },
                serializer = StealthPreferences.serializer(),
                defaultValue = StealthPreferencesRepository.DEFAULT,
                scope = backgroundScope,
                tag = "StealthTest",
                sanitize = StealthPreferencesRepository.sanitize,
            ),
        )
        val reconnects = mutableListOf<String>()
        val vm = StealthBridgesViewModel(pool, prefs, clock) { reconnects += it }
        val collectJob = backgroundScope.launch { vm.state.collect {} }
        advanceUntilIdle()

        // All core technical stealth and ultra-low-bandwidth protections default ON.
        assertTrue(vm.state.value.stealthEnabled)
        assertTrue(vm.state.value.iranBlackoutMode)
        assertTrue(vm.state.value.foregroundKeepalive)
        assertTrue(vm.state.value.unauthenticatedSealedSender)
        assertTrue(vm.state.value.constantCadenceCover)
        assertTrue(vm.state.value.preferTalkingHeadVideo)

        // Rejects malformed bridge URI cleanly.
        vm.onUriInputChange("not-a-bridge")
        vm.importBridge()
        advanceUntilIdle()
        assertTrue(vm.state.value.invalidUri)

        // Imports valid signed bridge URI and persists it.
        val pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        val uri = BridgeDescriptor(
            id = "tehran-nin-01",
            mode = BridgeMode.REALITY,
            endpointHost = "198.51.100.77",
            port = 443,
            coverSni = "www.cloudflare.com",
            bridgePubkey = pubB64,
            shortId = "01020304",
        ).toUri()
        vm.onUriInputChange(uri)
        vm.importBridge()
        assertEquals(listOf(uri), prefs.preferences.first { it.bridgeUris.isNotEmpty() }.bridgeUris)
        advanceUntilIdle()
        assertFalse(vm.state.value.invalidUri)
        assertEquals("tehran-nin-01", vm.state.value.importedBridgeId)
        assertEquals(1, vm.state.value.bridges.size)

        // Toggling protections off updates persisted state; re-enabling Iran Blackout Mode restores the full preset.
        vm.setIranBlackoutMode(false)
        vm.setStealthEnabled(false)
        vm.setForegroundKeepalive(false)
        assertFalse(prefs.preferences.first { !it.iranBlackoutMode && !it.stealthEnabled && !it.foregroundKeepalive }.iranBlackoutMode)
        advanceUntilIdle()
        assertFalse(vm.state.value.iranBlackoutMode)
        assertFalse(vm.state.value.stealthEnabled)
        assertFalse(vm.state.value.foregroundKeepalive)

        reconnects.clear()
        vm.setIranBlackoutMode(true)
        assertTrue(prefs.preferences.first { it.iranBlackoutMode }.iranBlackoutMode)
        advanceUntilIdle()
        assertTrue(vm.state.value.iranBlackoutMode)
        assertTrue(vm.state.value.stealthEnabled)
        assertTrue(vm.state.value.forceRelayCalls)
        assertTrue(vm.state.value.foregroundKeepalive)
        assertTrue(reconnects.isNotEmpty())

        // Removing bridge removes it from both pool and DataStore.
        vm.removeBridge("tehran-nin-01", uri)
        assertTrue(prefs.preferences.first { it.bridgeUris.isEmpty() }.bridgeUris.isEmpty())
        advanceUntilIdle()
        assertTrue(vm.state.value.bridges.isEmpty())

        // Eco mode selector defaults to AUTO and persists explicit overrides.
        assertEquals(EcoMode.AUTO, vm.state.value.ecoMode)
        vm.setEcoMode(EcoMode.ON)
        assertEquals(EcoMode.ON, prefs.preferences.first { it.ecoMode == EcoMode.ON }.ecoMode)
        advanceUntilIdle()
        assertEquals(EcoMode.ON, vm.state.value.ecoMode)
        vm.setEcoMode(EcoMode.OFF)
        assertEquals(EcoMode.OFF, prefs.preferences.first { it.ecoMode == EcoMode.OFF }.ecoMode)
        advanceUntilIdle()
        assertEquals(EcoMode.OFF, vm.state.value.ecoMode)
        collectJob.cancel()
    }
}
