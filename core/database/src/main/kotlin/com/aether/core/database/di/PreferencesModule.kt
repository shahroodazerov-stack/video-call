package com.aether.core.database.di

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.database.prefs.AccessibilityPreferences
import com.aether.core.database.prefs.AccessibilityPreferencesRepository
import com.aether.core.database.prefs.BackupPreferences
import com.aether.core.database.prefs.BackupPreferencesRepository
import com.aether.core.database.prefs.ChatAppearanceRepository
import com.aether.core.database.prefs.ChatAppearanceStore
import com.aether.core.database.prefs.JsonPreferencesStore
import com.aether.core.database.prefs.LanguagePreferences
import com.aether.core.database.prefs.LanguagePreferencesRepository
import com.aether.core.database.prefs.NotificationPreferences
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.database.prefs.SecurityPreferences
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.core.database.prefs.StealthPreferences
import com.aether.core.database.prefs.StealthPreferencesRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/** Process-lifetime I/O scope that owns every preferences DataStore. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class PreferencesScope

/**
 * Shared user-preference repositories (privacy, notifications, accessibility, language, …). They live in
 * `:core:database` so every feature and core module can read them without depending on `:feature:settings`.
 */
@Module
@InstallIn(SingletonComponent::class)
object PreferencesModule {
    @Provides
    @Singleton
    @PreferencesScope
    fun providePreferencesScope(dispatchers: AetherDispatchers): CoroutineScope = CoroutineScope(dispatchers.io + SupervisorJob())

    @Provides
    @Singleton
    fun providePrivacyPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): PrivacyPreferencesRepository = PrivacyPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = PrivacyPreferencesRepository.FILE_NAME,
            serializer = PrivacyPreferences.serializer(),
            defaultValue = PrivacyPreferencesRepository.DEFAULT,
            scope = scope,
            tag = PrivacyPreferencesRepository.TAG,
            sanitize = PrivacyPreferencesRepository.sanitize,
        ),
    )

    @Provides
    @Singleton
    fun provideSecurityPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): SecurityPreferencesRepository = SecurityPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = SecurityPreferencesRepository.FILE_NAME,
            serializer = SecurityPreferences.serializer(),
            defaultValue = SecurityPreferencesRepository.DEFAULT,
            scope = scope,
            tag = SecurityPreferencesRepository.TAG,
        ),
    )

    @Provides
    @Singleton
    fun provideChatAppearance(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): ChatAppearanceRepository = ChatAppearanceRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = ChatAppearanceRepository.FILE_NAME,
            serializer = ChatAppearanceStore.serializer(),
            defaultValue = ChatAppearanceRepository.DEFAULT,
            scope = scope,
            tag = ChatAppearanceRepository.TAG,
            sanitize = ChatAppearanceRepository.sanitize,
        ),
    )

    @Provides
    @Singleton
    fun provideNotificationPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): NotificationPreferencesRepository = NotificationPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = NotificationPreferencesRepository.FILE_NAME,
            serializer = NotificationPreferences.serializer(),
            defaultValue = NotificationPreferencesRepository.DEFAULT,
            scope = scope,
            tag = NotificationPreferencesRepository.TAG,
            sanitize = NotificationPreferencesRepository.sanitize,
        ),
    )

    @Provides
    @Singleton
    fun provideBackupPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): BackupPreferencesRepository = BackupPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = BackupPreferencesRepository.FILE_NAME,
            serializer = BackupPreferences.serializer(),
            defaultValue = BackupPreferencesRepository.DEFAULT,
            scope = scope,
            tag = BackupPreferencesRepository.TAG,
            sanitize = BackupPreferencesRepository.sanitize,
        ),
    )

    @Provides
    @Singleton
    fun provideLanguagePreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): LanguagePreferencesRepository = LanguagePreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = LanguagePreferencesRepository.FILE_NAME,
            serializer = LanguagePreferences.serializer(),
            defaultValue = LanguagePreferencesRepository.DEFAULT,
            scope = scope,
            tag = LanguagePreferencesRepository.TAG,
            sanitize = LanguagePreferencesRepository.sanitize,
        ),
    )

    @Provides
    @Singleton
    fun provideAccessibilityPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): AccessibilityPreferencesRepository = AccessibilityPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = AccessibilityPreferencesRepository.FILE_NAME,
            serializer = AccessibilityPreferences.serializer(),
            defaultValue = AccessibilityPreferencesRepository.DEFAULT,
            scope = scope,
            tag = AccessibilityPreferencesRepository.TAG,
        ),
    )

    @Provides
    @Singleton
    fun provideStealthPreferences(
        @ApplicationContext context: Context,
        @PreferencesScope scope: CoroutineScope,
    ): StealthPreferencesRepository = StealthPreferencesRepository(
        JsonPreferencesStore.create(
            context = context,
            fileName = StealthPreferencesRepository.FILE_NAME,
            serializer = StealthPreferences.serializer(),
            defaultValue = StealthPreferencesRepository.DEFAULT,
            scope = scope,
            tag = StealthPreferencesRepository.TAG,
            sanitize = StealthPreferencesRepository.sanitize,
        ),
    )
}
