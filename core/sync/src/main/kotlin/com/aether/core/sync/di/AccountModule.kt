package com.aether.core.sync.di

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.di.CryptoStorage
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.PreKeyStore
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.prekey.PreKeyServerApi
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.network.http.AetherHttpStack
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.relay.AuthTokenCache
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountPushEndpointRegistry
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.account.AndroidLocalDataWiper
import com.aether.core.sync.account.DeviceLinkManager
import com.aether.core.sync.account.DeviceLinkNotifications
import com.aether.core.sync.account.HttpAccountApi
import com.aether.core.sync.account.LocalDataWiper
import com.aether.core.sync.backup.BackupKeySource
import com.aether.core.sync.backup.StoredBackupKeySource
import com.aether.core.sync.calls.CallKeySender
import com.aether.core.sync.calls.CallSignalCipher
import com.aether.core.sync.calls.GroupCallRooms
import com.aether.core.sync.discovery.DiscoveryApi
import com.aether.core.sync.discovery.HttpDiscoveryApi
import com.aether.core.sync.history.HistoryStoreHandle
import com.aether.core.sync.history.HistoryTransferService
import com.aether.core.sync.history.HttpHistoryRelay
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.prekey.PreKeyBundleSource
import com.aether.core.sync.prekey.SessionBootstrapper
import com.aether.core.sync.push.PushEndpointRegistry
import com.aether.core.sync.recovery.MissingMessages
import com.aether.core.sync.sealed.HttpSenderCertificateApi
import com.aether.core.sync.sealed.SealedSenderEnvelopes
import com.aether.core.sync.sealed.SenderCertificates
import com.aether.core.sync.transparency.HttpKtApi
import com.aether.core.sync.transparency.KeyTransparencyMonitor
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.security.SecureRandom
import javax.inject.Singleton

/**
 * Phase 019 account layer: the persisted registration ([AccountStore]) is this device's [DeviceCredentials] and the
 * encrypted [AuthTokenCache]; [AccountManager] runs the backend auth flows; push addresses, backup keys, group-call
 * rooms, call-key delivery and on-demand session bootstrap are backed by the same gateway.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AccountModule {
    @Binds
    abstract fun bindDeviceCredentials(impl: AccountStore): DeviceCredentials

    @Binds
    abstract fun bindAuthTokenCache(impl: AccountStore): AuthTokenCache

    @Binds
    abstract fun bindDiscoveryApi(impl: HttpDiscoveryApi): DiscoveryApi

    @Binds
    abstract fun bindPushEndpointRegistry(impl: AccountPushEndpointRegistry): PushEndpointRegistry

    @Binds
    abstract fun bindBackupKeySource(impl: StoredBackupKeySource): BackupKeySource

    companion object {
        @Provides
        @Singleton
        fun provideAccountStore(@CryptoStorage blobs: SecureBlobStore): AccountStore = AccountStore(blobs)

        @Provides
        @Singleton
        fun provideAccountApi(stack: AetherHttpStack, config: NetworkConfig, authed: AuthenticatedHttp): HttpAccountApi =
            HttpAccountApi({ stack.client() }, config, authed)

        @Provides
        @Singleton
        fun provideAccountManager(
            store: AccountStore,
            api: HttpAccountApi,
            identityStore: IdentityStore,
            preKeyStore: PreKeyStore,
            preKeyApi: PreKeyServerApi,
            users: UserDao,
            clock: Clock,
            dispatchers: AetherDispatchers,
            random: SecureRandom,
            wiper: LocalDataWiper,
        ): AccountManager = AccountManager(store, api, identityStore, preKeyStore, preKeyApi, users, clock, dispatchers, random, wiper)

        @Provides
        @Singleton
        fun provideLocalDataWiper(@ApplicationContext context: Context, dispatchers: AetherDispatchers): LocalDataWiper =
            AndroidLocalDataWiper(context, dispatchers)

        @Provides
        @Singleton
        fun provideHistoryTransferService(
            chats: ChatDao,
            messages: MessageDao,
            users: UserDao,
            transaction: DatabaseTransactionRunner,
            identityStore: IdentityStore,
            http: AuthenticatedHttp,
            clock: Clock,
            dispatchers: AetherDispatchers,
            random: SecureRandom,
            linking: DeviceLinkManager,
        ): HistoryTransferService = HistoryTransferService(
            HistoryStoreHandle.of(chats, messages, users, transaction),
            identityStore,
            HttpHistoryRelay(http),
            clock,
            dispatchers,
            random,
            awaitCompanion = { linking.awaitCompanion() },
        )

        @Provides
        @Singleton
        fun provideDeviceLinkManager(
            @ApplicationContext context: Context,
            store: AccountStore,
            api: HttpAccountApi,
            identityStore: IdentityStore,
            accounts: AccountManager,
            devices: DeviceDao,
            clock: Clock,
            dispatchers: AetherDispatchers,
            random: SecureRandom,
            bootstrapper: SessionBootstrapper,
        ): DeviceLinkManager = DeviceLinkManager(
            store,
            api,
            identityStore,
            accounts::registerCompanion,
            devices,
            DeviceLinkNotifications(context),
            DeviceLinkNotifications.selfLabel(),
            clock,
            dispatchers,
            random,
            bootstrapper::refresh,
        )

        @Provides
        @Singleton
        fun providePushEndpointRegistry(store: AccountStore, api: HttpAccountApi): AccountPushEndpointRegistry =
            AccountPushEndpointRegistry(store, api)

        @Provides
        @Singleton
        fun provideBackupKeySource(@CryptoStorage blobs: SecureBlobStore, clock: Clock): StoredBackupKeySource =
            StoredBackupKeySource(blobs, clock)

        @Provides
        @Singleton
        fun provideGroupCallRooms(http: AuthenticatedHttp): GroupCallRooms = GroupCallRooms(http)

        @Provides
        @Singleton
        fun provideCallKeySender(outbox: OutboxProcessor, clock: Clock): CallKeySender = CallKeySender(outbox, clock)

        @Provides
        @Singleton
        fun provideSessionBootstrapper(
            bundles: PreKeyBundleSource,
            sessions: SessionManager,
            users: UserDao,
            devices: DeviceDao,
            clock: Clock,
            transparency: KeyTransparencyMonitor,
        ): SessionBootstrapper = SessionBootstrapper(bundles, sessions, users, devices, clock, transparency = transparency)

        @Provides
        @Singleton
        fun provideKeyTransparencyMonitor(
            http: AuthenticatedHttp,
            @CryptoStorage blobs: SecureBlobStore,
            clock: Clock,
        ): KeyTransparencyMonitor = HttpKtApi(http).let { api -> KeyTransparencyMonitor(api, blobs, clock, consistency = api) }

        @Provides
        @Singleton
        fun provideCallSignalCipher(
            sessions: SessionManager,
            devices: DeviceDao,
            bootstrapper: SessionBootstrapper,
            credentials: DeviceCredentials,
            missing: MissingMessages,
        ): CallSignalCipher = CallSignalCipher(sessions, devices, bootstrapper, credentials, missing::resetSession)

        @Provides
        @Singleton
        fun provideSenderCertificates(
            http: AuthenticatedHttp,
            @CryptoStorage blobs: SecureBlobStore,
            identity: IdentityStore,
            credentials: DeviceCredentials,
            clock: Clock,
        ): SenderCertificates = SenderCertificates(HttpSenderCertificateApi(http), blobs, identity, credentials, clock)

        @Provides
        @Singleton
        fun provideSealedSenderEnvelopes(
            certificates: SenderCertificates,
            identity: IdentityStore,
            sessions: SessionManager,
            clock: Clock,
        ): SealedSenderEnvelopes = SealedSenderEnvelopes(certificates, identity, sessions, clock)
    }
}
