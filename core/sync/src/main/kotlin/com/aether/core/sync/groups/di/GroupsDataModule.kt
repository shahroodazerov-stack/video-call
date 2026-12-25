package com.aether.core.sync.groups.di

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.Clock
import com.aether.core.crypto.group.SenderKeyStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChannelDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.CommunityDao
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.prefs.PrivacyPreferencesRepository
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingGuard
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.fanout.GroupCryptoSession
import com.aether.core.sync.fanout.LocalDeviceAddress
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.fanout.SenderKeyPolicy
import com.aether.core.sync.fanout.SenderKeyShareLedger
import com.aether.core.sync.groups.AdminLogEventHandler
import com.aether.core.sync.groups.ChannelEventInterceptor
import com.aether.core.sync.groups.ChannelRepository
import com.aether.core.sync.groups.CommunityRepository
import com.aether.core.sync.groups.ContentFilter
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.groups.EveryoneMentionFilter
import com.aether.core.sync.groups.GroupAddPolicy
import com.aether.core.sync.groups.GroupAdminLog
import com.aether.core.sync.groups.GroupAvatarStore
import com.aether.core.sync.groups.GroupEventApplier
import com.aether.core.sync.groups.GroupEventHandler
import com.aether.core.sync.groups.GroupEventSender
import com.aether.core.sync.groups.GroupInviteEventHandler
import com.aether.core.sync.groups.GroupInviteRepository
import com.aether.core.sync.groups.GroupPostingInterceptor
import com.aether.core.sync.groups.GroupPostingPolicy
import com.aether.core.sync.groups.GroupRepository
import com.aether.core.sync.groups.GroupSenderKeyPolicy
import com.aether.core.sync.groups.SelfUserId
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.OutboxTransport
import com.aether.core.sync.stories.StoryDistributions
import com.aether.core.sync.stories.StorySenderKeyPolicy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

/** Process-lifetime scope for group background work (Sender Key distribution, delta polling, live location). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GroupsScope

/**
 * Data layer of groups, communities and channels (Phases 110–118).
 *
 * The wire side is wired in `OutboxModule` (group payloads are sealed once by `SenderKeyFanOutSealer`) and
 * `InboundModule` (`SenderKeyEnvelopeOpener` opens SKDMs and Sender-Key envelopes; `PowerFeaturesInboundApplier`
 * routes group events to [GroupEventApplier]).
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class GroupsDataModule {
    @Multibinds
    abstract fun groupEventHandlers(): Set<GroupEventHandler>

    @Multibinds
    abstract fun contentInterceptors(): Set<ContentInterceptor>

    @Multibinds
    abstract fun contentFilters(): Set<ContentFilter>

    companion object {
        @Provides
        @Singleton
        @GroupsScope
        fun provideGroupsScope(dispatchers: AetherDispatchers): CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.default)

        @Provides
        fun provideSelfUserId(credentials: DeviceCredentials): SelfUserId = SelfUserId { credentials.userId().toString() }

        @Provides
        fun provideLocalDeviceAddress(credentials: DeviceCredentials): LocalDeviceAddress =
            LocalDeviceAddress { ProtocolAddress(credentials.userId().toString(), credentials.deviceId()) }

        @Provides
        @Singleton
        fun provideGroupCryptoSession(store: SenderKeyStore, sessions: SessionManager, address: LocalDeviceAddress): GroupCryptoSession =
            GroupCryptoSession(store, sessions, address)

        @Provides
        fun provideSenderKeyPolicy(groups: GroupDao, users: UserDao, stories: StoryDistributions): SenderKeyPolicy =
            StorySenderKeyPolicy(GroupSenderKeyPolicy(groups), stories, groups, users)

        @Provides
        @Singleton
        fun provideSenderKeyDistributor(
            crypto: GroupCryptoSession,
            sessions: SessionManager,
            devices: DeviceDao,
            meta: DbMetaDao,
            policy: SenderKeyPolicy,
            transport: OutboxTransport,
            ulids: UlidGenerator,
            clock: Clock,
        ): SenderKeyDistributor =
            SenderKeyDistributor(crypto, sessions, devices, SenderKeyShareLedger(meta, clock), policy, transport, ulids)

        @Provides
        @Singleton
        fun provideGroupAdminLog(
            @ApplicationContext context: Context,
            meta: DbMetaDao,
            ulids: UlidGenerator,
            clock: Clock,
            dispatchers: AetherDispatchers,
        ): GroupAdminLog = GroupAdminLog(File(context.filesDir, "group_admin_logs"), meta, ulids, clock, dispatchers)

        @Provides
        @IntoSet
        fun provideAdminLogEventHandler(log: GroupAdminLog): GroupEventHandler = AdminLogEventHandler(log)

        /** Group permissions and Slow Mode for `MessageRepository.send` (Phase 111). */
        @Provides
        fun provideOutgoingGuard(groups: GroupDao, messages: MessageDao, self: SelfUserId): OutgoingGuard =
            GroupPostingPolicy(groups, messages, self)

        @Provides
        @IntoSet
        fun provideGroupPostingInterceptor(groups: GroupDao): ContentInterceptor = GroupPostingInterceptor(groups)

        @Provides
        @Singleton
        @Suppress("LongParameterList") // One provider wiring the repository's collaborators; each is a distinct binding.
        fun provideGroupInviteRepository(
            transaction: DatabaseTransactionRunner,
            groups: GroupDao,
            users: UserDao,
            meta: DbMetaDao,
            repository: GroupRepository,
            events: GroupEventSender,
            distributor: SenderKeyDistributor,
            clock: Clock,
            self: SelfUserId,
        ): GroupInviteRepository = GroupInviteRepository(transaction, groups, users, meta, repository, events, distributor, clock, self)

        @Provides
        @IntoSet
        fun provideGroupInviteEventHandler(invites: GroupInviteRepository): GroupEventHandler = GroupInviteEventHandler(invites)

        @Provides
        @Singleton
        @Suppress("LongParameterList") // One provider wiring the repository's collaborators; each is a distinct binding.
        fun provideChannelRepository(
            transaction: DatabaseTransactionRunner,
            channels: ChannelDao,
            groups: GroupDao,
            users: UserDao,
            messages: MessageDao,
            reactions: ReactionDao,
            meta: DbMetaDao,
            outbox: OutboxProcessor,
            distributor: SenderKeyDistributor,
            posting: MessageRepository,
            groupRepository: GroupRepository,
            invites: GroupInviteRepository,
            ulids: UlidGenerator,
            clock: Clock,
            self: SelfUserId,
            @GroupsScope scope: CoroutineScope,
        ): ChannelRepository = ChannelRepository(
            transaction,
            channels,
            groups,
            users,
            messages,
            reactions,
            meta,
            outbox,
            distributor,
            posting,
            groupRepository,
            invites,
            ulids,
            clock,
            self,
            scope,
        )

        @Provides
        @IntoSet
        fun provideChannelEventInterceptor(channels: ChannelRepository): ContentInterceptor = ChannelEventInterceptor(channels)

        @Provides
        @IntoSet
        fun provideEveryoneMentionFilter(groups: GroupDao): ContentFilter = EveryoneMentionFilter(groups)

        @Provides
        fun provideGroupEventSender(outbox: OutboxProcessor): GroupEventSender = GroupEventSender(outbox)

        @Provides
        @Singleton
        fun provideGroupAvatarStore(@ApplicationContext context: Context, dispatchers: AetherDispatchers): GroupAvatarStore =
            GroupAvatarStore(File(context.filesDir, "group_avatars"), dispatchers)

        @Provides
        @Singleton
        @Suppress("LongParameterList") // One provider wiring the repository's collaborators; each is a distinct binding.
        fun provideGroupRepository(
            transaction: DatabaseTransactionRunner,
            groups: GroupDao,
            chats: ChatDao,
            users: UserDao,
            events: GroupEventSender,
            distributor: SenderKeyDistributor,
            avatars: GroupAvatarStore,
            hlc: HybridLogicalClock,
            ulids: UlidGenerator,
            clock: Clock,
            self: SelfUserId,
            @GroupsScope scope: CoroutineScope,
            adminLog: GroupAdminLog,
            communities: CommunityDao,
            messages: MessageDao,
        ): GroupRepository = GroupRepository(
            transaction,
            groups,
            chats,
            users,
            events,
            distributor,
            avatars,
            hlc,
            ulids,
            clock,
            self,
            scope,
            adminLog,
            communities,
            messages,
        )

        @Provides
        @Singleton
        fun provideCommunityRepository(
            communities: CommunityDao,
            groups: GroupDao,
            repository: GroupRepository,
            ulids: UlidGenerator,
            clock: Clock,
            self: SelfUserId,
        ): CommunityRepository = CommunityRepository(communities, groups, repository, ulids, clock, self)

        @Provides
        @Singleton
        @Suppress("LongParameterList") // One provider wiring the applier's collaborators; each is a distinct binding.
        fun provideGroupEventApplier(
            groups: GroupDao,
            chats: ChatDao,
            users: UserDao,
            communities: CommunityDao,
            avatars: GroupAvatarStore,
            distributor: SenderKeyDistributor,
            hlc: HybridLogicalClock,
            self: SelfUserId,
            @GroupsScope scope: CoroutineScope,
            handlers: Set<@JvmSuppressWildcards GroupEventHandler>,
            messages: MessageDao,
            meta: DbMetaDao,
            privacy: PrivacyPreferencesRepository,
            address: LocalDeviceAddress,
            events: GroupEventSender,
        ): GroupEventApplier = GroupEventApplier(
            groups,
            chats,
            users,
            communities,
            avatars,
            distributor,
            hlc,
            self,
            scope,
            handlers,
            messages,
            GroupAddPolicy(users, meta, { privacy.preferences.first() }, address),
            events,
        )
    }
}
