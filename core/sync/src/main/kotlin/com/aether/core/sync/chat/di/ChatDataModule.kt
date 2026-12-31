package com.aether.core.sync.chat.di

import android.content.Context
import androidx.work.WorkManager
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.StarDao
import com.aether.core.database.dao.UserDao
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.relay.AppVisibility
import com.aether.core.network.relay.ConnectionState
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.sync.chat.ChatAddressing
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.ExpirationScheduler
import com.aether.core.sync.chat.IdentitySafetyNumberRepository
import com.aether.core.sync.chat.MessageDispatcher
import com.aether.core.sync.chat.MessageReminderRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.PendingMediaReleaser
import com.aether.core.sync.chat.PresenceRepository
import com.aether.core.sync.chat.ResolvedChatPrivacy
import com.aether.core.sync.chat.RoomChatRepository
import com.aether.core.sync.chat.RoomMessageRepository
import com.aether.core.sync.chat.SafetyNumberRepository
import com.aether.core.sync.chat.ScheduledSendScheduler
import com.aether.core.sync.chat.SecureFileShredder
import com.aether.core.sync.chat.WorkManagerReminderRepository
import com.aether.core.sync.chat.WorkManagerTimer
import com.aether.core.sync.chat.WorkTimer
import com.aether.core.sync.crdt.HybridLogicalClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.flow.combine

/**
 * Chat data layer (Phases 089–109). `:app` additionally starts [PendingMediaReleaser.start] and
 * [PresenceRepository.start] from its process scope, calls [ScheduledSendScheduler.rearm] / [ExpirationScheduler.rearm]
 * on start-up. Presence and receipts follow the privacy dashboard through [ResolvedChatPrivacy].
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ChatDataModule {
    @Binds
    abstract fun bindChatRepository(impl: RoomChatRepository): ChatRepository

    @Binds
    abstract fun bindMessageRepository(impl: RoomMessageRepository): MessageRepository

    @Binds
    abstract fun bindSafetyNumberRepository(impl: IdentitySafetyNumberRepository): SafetyNumberRepository

    companion object {
        @Provides
        @Singleton
        fun provideWorkTimer(@ApplicationContext context: Context): WorkTimer = WorkManagerTimer { WorkManager.getInstance(context) }

        @Provides
        @Singleton
        fun provideScheduledSendScheduler(
            messages: MessageDao,
            dispatcher: MessageDispatcher,
            timer: WorkTimer,
            clock: Clock,
            dispatchers: AetherDispatchers,
            transaction: DatabaseTransactionRunner,
        ): ScheduledSendScheduler = ScheduledSendScheduler(messages, dispatcher, timer, clock, dispatchers, transaction)

        @Provides
        @Singleton
        fun provideExpirationScheduler(
            messages: MessageDao,
            shredder: SecureFileShredder,
            timer: WorkTimer,
            clock: Clock,
            dispatchers: AetherDispatchers,
        ): ExpirationScheduler = ExpirationScheduler(messages, shredder, timer, clock, dispatchers)

        @Provides
        @Singleton
        fun providePendingMediaReleaser(
            attachments: AttachmentDao,
            messages: MessageDao,
            dispatcher: MessageDispatcher,
            dispatchers: AetherDispatchers,
        ): PendingMediaReleaser = PendingMediaReleaser(attachments, messages, dispatcher, dispatchers)

        @Provides
        @Singleton
        fun provideReminderRepository(
            @ApplicationContext context: Context,
            stars: StarDao,
            hlc: HybridLogicalClock,
            clock: Clock,
            dispatchers: AetherDispatchers,
        ): MessageReminderRepository = WorkManagerReminderRepository(stars, { WorkManager.getInstance(context) }, hlc, clock, dispatchers)

        @Provides
        @Singleton
        fun providePresenceRepository(
            relay: RelayClient,
            scheduler: PriorityFrameScheduler,
            estimator: NetworkQualityEstimator,
            privacy: ResolvedChatPrivacy,
            users: UserDao,
            addressing: ChatAddressing,
            clock: Clock,
            visibility: AppVisibility,
            chats: ChatDao,
            groups: GroupDao,
        ): PresenceRepository = PresenceRepository(
            relay.presence,
            scheduler::presence,
            estimator.profile,
            privacy.settings,
            users,
            addressing,
            clock,
            announcements = combine(relay.state, visibility.foreground) { state, foreground ->
                foreground.takeIf { state is ConnectionState.Connected }
            },
            audience = { chats.recentDirectPeers(PresenceRepository.ONLINE_AUDIENCE) },
            groupMembers = { scope ->
                Ulid.parseOrNull(scope)?.let { id -> groups.activeMembers(id).map { it.userId.toString() } }.orEmpty()
            },
            visibility = privacy::presenceVisibility,
        )
    }
}
