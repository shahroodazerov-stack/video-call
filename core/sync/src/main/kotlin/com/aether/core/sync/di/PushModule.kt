package com.aether.core.sync.di

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.network.relay.RelayClient
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.engine.BackgroundCatchUp
import com.aether.core.sync.engine.RelayLink
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.push.AndroidWakeLock
import com.aether.core.sync.push.FcmPushProvider
import com.aether.core.sync.push.MessageNotifier
import com.aether.core.sync.push.NotificationDispatcher
import com.aether.core.sync.push.PushEndpointRegistry
import com.aether.core.sync.push.PushManager
import com.aether.core.sync.push.PushTokens
import com.aether.core.sync.push.PushWakeHandler
import com.aether.core.sync.push.UnifiedPushProvider
import com.aether.core.sync.push.WakeLockHolder
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Push wiring. Requires `PushEndpointRegistry` (account feature) and `MessageNotifier` (notifications feature).
 * Call `PushManager.start(scope)` and `NotificationDispatcher.start(scope)` at app start.
 */
@Module
@InstallIn(SingletonComponent::class)
object PushModule {
    @Provides
    @Singleton
    fun providePushTokens(): PushTokens = PushTokens()

    @Provides
    @Singleton
    fun providePushManager(@ApplicationContext context: Context, tokens: PushTokens, registry: PushEndpointRegistry): PushManager =
        PushManager(listOf(FcmPushProvider(context), UnifiedPushProvider(context)), tokens, registry)

    @Provides
    @Singleton
    fun provideWakeLock(@ApplicationContext context: Context): WakeLockHolder = AndroidWakeLock(context)

    @Provides
    @Singleton
    fun provideBackgroundCatchUp(
        relay: RelayClient,
        engine: SyncEngine,
        outbox: OutboxProcessor,
        accounts: Lazy<AccountManager>,
    ): BackgroundCatchUp = BackgroundCatchUp(
        link = object : RelayLink {
            override suspend fun revive() = relay.revive()

            override suspend fun awaitUp() {
                relay.session.first { it?.isOpen == true }
            }
        },
        sync = engine,
        outbox = outbox,
        registered = { accounts.get().state.first { it != AccountState.Loading } is AccountState.Registered },
    )

    @Provides
    @Singleton
    fun providePushWakeHandler(
        catchUp: BackgroundCatchUp,
        wakeLock: WakeLockHolder,
        dispatchers: AetherDispatchers,
    ): PushWakeHandler = PushWakeHandler(catchUp, wakeLock, dispatchers)

    @Provides
    @Singleton
    fun provideNotificationDispatcher(engine: SyncEngine, notifier: MessageNotifier): NotificationDispatcher =
        NotificationDispatcher(engine, notifier)
}
