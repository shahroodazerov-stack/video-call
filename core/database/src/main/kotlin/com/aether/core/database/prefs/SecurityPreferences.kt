package com.aether.core.database.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** Security behaviour: identity-key change handling (Phase 169) and the incognito keyboard (rework 033). */
@Serializable
data class SecurityPreferences(
    /** Show the "security code changed" banner (and a notification) when any contact's key changes. */
    val safetyNumberChangeAlerts: Boolean = true,
    /** Block sending to a *verified* contact whose key changed until the user re-approves it. */
    val blockSendOnVerifiedChange: Boolean = true,
    /** Ask for the Two-Step Verification PIN periodically so it is not forgotten. */
    val twoStepPinReminders: Boolean = true,
    /** Ask keyboards not to learn from (or sync) anything typed in the app (`IME_FLAG_NO_PERSONALIZED_LEARNING`). */
    val incognitoKeyboard: Boolean = false,
    /** Ask for the phone's fingerprint, face or screen lock before showing the app. */
    val appLock: Boolean = false,
)

class SecurityPreferencesRepository(private val store: JsonPreferencesStore<SecurityPreferences>) {
    val preferences: Flow<SecurityPreferences> = store.data

    val safetyNumberChangeAlerts: Flow<Boolean> = preferences.map { it.safetyNumberChangeAlerts }.distinctUntilChanged()

    suspend fun setSafetyNumberChangeAlerts(enabled: Boolean) = store.update { it.copy(safetyNumberChangeAlerts = enabled) }

    suspend fun setBlockSendOnVerifiedChange(enabled: Boolean) = store.update { it.copy(blockSendOnVerifiedChange = enabled) }

    val incognitoKeyboard: Flow<Boolean> = preferences.map { it.incognitoKeyboard }.distinctUntilChanged()

    suspend fun setTwoStepPinReminders(enabled: Boolean) = store.update { it.copy(twoStepPinReminders = enabled) }

    suspend fun setIncognitoKeyboard(enabled: Boolean) = store.update { it.copy(incognitoKeyboard = enabled) }

    suspend fun setAppLock(enabled: Boolean) = store.update { it.copy(appLock = enabled) }

    companion object {
        const val FILE_NAME = "aether_security_preferences.json"
        const val TAG = "SecurityPrefs"
        val DEFAULT = SecurityPreferences()
    }
}
