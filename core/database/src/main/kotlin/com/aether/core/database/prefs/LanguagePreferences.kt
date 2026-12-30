package com.aether.core.database.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** Languages shipped by پیام‌رسان (Pure Persian RTL, matching `res/xml/locales_config.xml`). */
enum class AppLanguage(val tag: String) {
    Persian("fa"),
    ;

    val isRtl: Boolean get() = true

    companion object {
        /** Matches by language subtag, so `fa-IR` maps to [Persian]; `null` for unsupported tags. */
        fun fromTag(tag: String?): AppLanguage? {
            val language = tag?.substringBefore('-')?.substringBefore('_')?.lowercase() ?: return null
            return entries.firstOrNull { it.tag == language }
        }
    }
}

/**
 * Per-app language preference (Pure Persian RTL by default).
 */
@Serializable
data class LanguagePreferences(val appLanguageTag: String? = AppLanguage.Persian.tag) {
    val language: AppLanguage? get() = AppLanguage.fromTag(appLanguageTag) ?: AppLanguage.Persian

    fun sanitized(): LanguagePreferences = copy(appLanguageTag = (AppLanguage.fromTag(appLanguageTag) ?: AppLanguage.Persian).tag)
}

class LanguagePreferencesRepository(private val store: JsonPreferencesStore<LanguagePreferences>) {
    val preferences: Flow<LanguagePreferences> = store.data

    val language: Flow<AppLanguage?> = preferences.map { it.language }.distinctUntilChanged()

    suspend fun setLanguage(language: AppLanguage?) = store.update { it.copy(appLanguageTag = language?.tag) }

    companion object {
        const val FILE_NAME = "aether_language_preferences.json"
        const val TAG = "LanguagePrefs"
        val DEFAULT = LanguagePreferences()
        val sanitize: (LanguagePreferences) -> LanguagePreferences = LanguagePreferences::sanitized
    }
}
