package com.aether.core.database.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Ultra-Lean / Eco rendering and memory budget policy.
 *
 * - [AUTO]: enables automatically on low-RAM devices, OS Battery Saver, or Stealth / Iran Blackout Mode.
 * - [ON]: always active (0-tick static wallpapers, no real-time Haze blur FBOs, tightest caches).
 * - [OFF]: always use full animations and blur regardless of power/network profile.
 */
@Serializable
enum class EcoMode {
    AUTO,
    ON,
    OFF,
}

object EcoModePolicy {
    fun isEcoActive(
        mode: EcoMode,
        isLowRamDevice: Boolean,
        isPowerSaveMode: Boolean,
        @Suppress("UNUSED_PARAMETER") stealthOrBlackout: Boolean = false,
    ): Boolean = when (mode) {
        EcoMode.ON -> true
        EcoMode.OFF -> false
        EcoMode.AUTO -> isLowRamDevice || isPowerSaveMode
    }
}

/**
 * Persisted censorship-resistance, ultra-low calling, and Eco mode preferences.
 *
 * All technical stealth, ultra-low-bandwidth (`320 b/s` texting & `<= 4 kbps` calling),
 * sealed-sender encryption, and traffic-cadence protections are enabled by default so
 * everyday users never have to configure complex networking flags.
 *
 * Stored via DataStore in `:core:database` so `:app` hydrates `BridgePool` and Eco rendering at startup
 * and `:feature:settings` (and onboarding) can configure bridges before registration.
 */
@Serializable
data class StealthPreferences(
    val stealthEnabled: Boolean = true,
    val iranBlackoutMode: Boolean = true,
    val foregroundKeepalive: Boolean = true,
    val unauthenticatedSealedSender: Boolean = true,
    val bridgeUris: List<String> = emptyList(),
    val constantCadenceCover: Boolean = true,
    val autoPlaySemanticTts: Boolean = false,
    val preferTalkingHeadVideo: Boolean = true,
    val ecoMode: EcoMode = EcoMode.AUTO,
)

class StealthPreferencesRepository(private val store: JsonPreferencesStore<StealthPreferences>) {
    val preferences: Flow<StealthPreferences> = store.data

    suspend fun setStealthEnabled(enabled: Boolean) {
        store.update { it.copy(stealthEnabled = enabled) }
    }

    suspend fun setIranBlackoutMode(enabled: Boolean) {
        store.update { current ->
            current.copy(
                iranBlackoutMode = enabled,
                stealthEnabled = if (enabled) true else current.stealthEnabled,
                foregroundKeepalive = if (enabled) true else current.foregroundKeepalive,
            )
        }
    }

    suspend fun setForegroundKeepalive(enabled: Boolean) {
        store.update { it.copy(foregroundKeepalive = enabled) }
    }

    suspend fun setUnauthenticatedSealedSender(enabled: Boolean) {
        store.update { it.copy(unauthenticatedSealedSender = enabled) }
    }

    suspend fun setConstantCadenceCover(enabled: Boolean) {
        store.update { it.copy(constantCadenceCover = enabled) }
    }

    suspend fun setAutoPlaySemanticTts(enabled: Boolean) {
        store.update { it.copy(autoPlaySemanticTts = enabled) }
    }

    suspend fun setPreferTalkingHeadVideo(enabled: Boolean) {
        store.update { it.copy(preferTalkingHeadVideo = enabled) }
    }

    suspend fun setEcoMode(mode: EcoMode) {
        store.update { it.copy(ecoMode = mode) }
    }

    suspend fun addBridgeUri(uri: String) {
        val clean = uri.trim()
        if (clean.isEmpty()) return
        store.update { current ->
            val updated = (current.bridgeUris.filterNot { it == clean } + clean).takeLast(MAX_BRIDGES)
            current.copy(bridgeUris = updated)
        }
    }

    suspend fun removeBridgeUri(uri: String) {
        val clean = uri.trim()
        store.update { current -> current.copy(bridgeUris = current.bridgeUris.filterNot { it == clean }) }
    }

    suspend fun replaceBridgeUris(uris: List<String>) {
        store.update { it.copy(bridgeUris = uris.map(String::trim).filter(String::isNotEmpty).distinct().takeLast(MAX_BRIDGES)) }
    }

    companion object {
        const val FILE_NAME = "stealth_preferences.json"
        const val TAG = "StealthPrefs"
        const val MAX_BRIDGES = 32
        val DEFAULT = StealthPreferences()

        val sanitize: (StealthPreferences) -> StealthPreferences = { prefs ->
            val cleanUris = prefs.bridgeUris
                .map(String::trim)
                .filter { it.startsWith("aether-bridge://v1/") }
                .distinct()
                .takeLast(MAX_BRIDGES)
            prefs.copy(bridgeUris = cleanUris)
        }
    }
}
