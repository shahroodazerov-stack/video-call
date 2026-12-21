package com.aether.feature.settings.di

import android.content.Context
import com.aether.core.common.diagnostics.CrashReportStore
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupRestoreSink
import com.aether.core.crypto.backup.BackupRestorer
import com.aether.core.crypto.di.CryptoStorage
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.database.prefs.BackupPreferencesRepository
import com.aether.core.sync.runtime.MessagingRuntime
import com.aether.feature.settings.backup.BackupCoordinator
import com.aether.feature.settings.backup.BackupCredentialVault
import com.aether.feature.settings.backup.BackupScheduler
import com.aether.feature.settings.backup.PasskeyPrfClient
import com.aether.feature.settings.backup.WorkManagerBackupScheduler
import com.aether.feature.settings.devices.LinkedDevicesGateway
import com.aether.feature.settings.devices.ManagedLinkedDevices
import com.aether.feature.settings.language.AppCompatLocaleController
import com.aether.feature.settings.language.AppLocaleController
import com.aether.feature.settings.security.AccountDeletionGateway
import com.aether.feature.settings.security.ManagedAccountDeletion
import com.aether.feature.settings.security.PasskeyCreator
import com.aether.feature.settings.security.TwoStepPinManager
import com.aether.feature.settings.security.TwoStepVerificationGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.security.SecureRandom
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Settings-owned singletons. Interfaces implemented outside this module (network/server gateways) are bound in
 * `:app`: [TwoStepVerificationGateway], [com.aether.feature.settings.security.PasskeyGateway],
 * [com.aether.feature.settings.backup.BackupRelyingParty], plus `:core:crypto`'s backup blob store and snapshot source.
 */
@Module
@InstallIn(SingletonComponent::class)
object SettingsModule {
    @Provides
    @Singleton
    fun provideTwoStepPinManager(
        @CryptoStorage store: SecureBlobStore,
        gateway: TwoStepVerificationGateway,
        clock: Clock,
        dispatchers: AetherDispatchers,
        random: SecureRandom,
    ): TwoStepPinManager = TwoStepPinManager(store, gateway, clock, dispatchers, random = random)

    /** Phase 193: the same app-private, non-backed-up directory the crash handler in `:app` writes to. */
    @Provides
    @Singleton
    fun provideCrashReportStore(@ApplicationContext context: Context): CrashReportStore =
        CrashReportStore(File(context.noBackupFilesDir, CrashReportStore.DIRECTORY_NAME))

    @Provides
    fun providePasskeyCreator(): PasskeyCreator = PasskeyCreator()

    @Provides
    fun providePasskeyPrfClient(): PasskeyPrfClient = PasskeyPrfClient()

    @Provides
    @Singleton
    fun provideBackupCredentialVault(@CryptoStorage store: SecureBlobStore): BackupCredentialVault = BackupCredentialVault(store)

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideBackupCoordinator(
        vault: BackupCredentialVault,
        preferences: BackupPreferencesRepository,
        engine: Provider<BackupEngine>,
        restorer: Provider<BackupRestorer>,
        scheduler: BackupScheduler,
        clock: Clock,
        dispatchers: AetherDispatchers,
        restoreSink: Provider<BackupRestoreSink>,
        messaging: Provider<MessagingRuntime>,
    ): BackupCoordinator = BackupCoordinator(
        vault, preferences, engine, restorer, scheduler, clock, dispatchers, restoreSink, onRestored = { messaging.get().rearmTimers() },
    )
}

@Module
@InstallIn(SingletonComponent::class)
interface SettingsBindings {
    @Binds
    fun bindBackupScheduler(impl: WorkManagerBackupScheduler): BackupScheduler

    @Binds
    fun bindAppLocaleController(impl: AppCompatLocaleController): AppLocaleController

    @Binds
    fun bindLinkedDevicesGateway(impl: ManagedLinkedDevices): LinkedDevicesGateway

    @Binds
    fun bindAccountDeletionGateway(impl: ManagedAccountDeletion): AccountDeletionGateway
}
