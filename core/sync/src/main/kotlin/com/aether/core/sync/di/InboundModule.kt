package com.aether.core.sync.di

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.ChecklistDao
import com.aether.core.database.dao.DraftDao
import com.aether.core.database.dao.FolderDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.PinDao
import com.aether.core.database.dao.PollDao
import com.aether.core.database.dao.ReactionDao
import com.aether.core.database.dao.StarDao
import com.aether.core.database.dao.SyncStateDao
import com.aether.core.database.dao.UserDao
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.sync.calls.CallKeyInbox
import com.aether.core.sync.chat.ChatAddressing
import com.aether.core.sync.chat.SecureFileShredder
import com.aether.core.sync.crdt.CrdtOperationApplier
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.crdt.LocalOperations
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.ReattachCoordinator
import com.aether.core.sync.engine.RelayInboundSource
import com.aether.core.sync.engine.SchedulerServerAckSink
import com.aether.core.sync.engine.ServerAckSink
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.fanout.SenderKeyEnvelopeOpener
import com.aether.core.sync.groups.ContentFilter
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.groups.GroupEventApplier
import com.aether.core.sync.groups.PowerFeaturesInboundApplier
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.InboundApplier
import com.aether.core.sync.inbound.InboundEnvelopeOpener
import com.aether.core.sync.inbound.OperationApplier
import com.aether.core.sync.inbound.SessionEnvelopeOpener
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.sealed.SealedSenderEnvelopes
import com.aether.core.sync.selfsync.AccountStateSync
import com.aether.core.sync.selfsync.ChatRefs
import com.aether.core.sync.selfsync.SelfSyncApplier
import com.aether.core.sync.transparency.KeyTransparencyMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.flow.filterNotNull

/** Inbound pipeline wiring. Call `SyncEngine.start(scope)` and `ReattachCoordinator.start(scope)` from the app's process scope. */
@Module
@InstallIn(SingletonComponent::class)
object InboundModule {
    @Provides
    fun provideOpener(
        sessions: SessionManager,
        compressor: ZstdDictionaryCompressor,
        senderKeys: SenderKeyDistributor,
        sealedSender: SealedSenderEnvelopes,
        transparency: KeyTransparencyMonitor,
    ): InboundEnvelopeOpener =
        SenderKeyEnvelopeOpener(SessionEnvelopeOpener(sessions, compressor, sealedSender, transparency), senderKeys, compressor)

    @Provides
    fun provideOperationApplier(
        messages: MessageDao,
        reactions: ReactionDao,
        polls: PollDao,
        checklists: ChecklistDao,
        hlc: HybridLogicalClock,
        pins: PinDao,
        chats: ChatDao,
        groups: GroupDao,
        addressing: ChatAddressing,
    ): OperationApplier = CrdtOperationApplier(messages, reactions, polls, checklists, hlc, pins, chats, groups) { addressing.selfUserId() }

    @Provides
    @Singleton
    fun provideCallKeyInbox(): CallKeyInbox = CallKeyInbox()

    @Provides
    fun provideChatRefs(chats: ChatDao, groups: GroupDao): ChatRefs = ChatRefs(chats, groups)

    @Provides
    @Suppress("LongParameterList")
    fun provideSelfSyncApplier(
        chats: ChatDao,
        refs: ChatRefs,
        messages: MessageDao,
        stars: StarDao,
        drafts: DraftDao,
        folders: FolderDao,
        hlc: HybridLogicalClock,
        shredder: SecureFileShredder,
    ): SelfSyncApplier = SelfSyncApplier(chats, refs, messages, stars, drafts, folders, hlc) { shredder.shred(it) }

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideAccountStateSync(
        transaction: DatabaseTransactionRunner,
        hlc: HybridLogicalClock,
        outbox: OutboxProcessor,
        chats: ChatDao,
        refs: ChatRefs,
        drafts: DraftDao,
        stars: StarDao,
        folders: FolderDao,
    ): AccountStateSync = AccountStateSync(transaction, hlc, outbox, chats, refs, drafts, stars, folders)

    @Provides
    @Suppress("LongParameterList")
    fun provideApplier(
        chats: ChatDao,
        users: UserDao,
        messages: MessageDao,
        operations: OperationApplier,
        callKeys: CallKeyInbox,
        polls: PollDao,
        selfSync: SelfSyncApplier,
        addressing: ChatAddressing,
        groupEvents: GroupEventApplier,
        interceptors: Set<@JvmSuppressWildcards ContentInterceptor>,
        filters: Set<@JvmSuppressWildcards ContentFilter>,
    ): InboundApplier = PowerFeaturesInboundApplier(
        ContentApplier(chats, users, messages, operations, callKeys, polls, selfSync) { addressing.selfUserId() },
        groupEvents,
        interceptors.sortedBy { it.javaClass.name },
        filters.sortedBy { it.javaClass.name },
    )

    @Provides
    @Singleton
    fun provideLocalOperations(
        transaction: DatabaseTransactionRunner,
        hlc: HybridLogicalClock,
        outbox: OutboxProcessor,
        messages: MessageDao,
        reactions: ReactionDao,
        pins: PinDao,
        chats: ChatDao,
        credentials: DeviceCredentials,
    ): LocalOperations = LocalOperations(transaction, hlc, outbox, messages, reactions, pins, chats) { credentials.userId().toString() }

    @Provides
    fun provideInboundSource(relay: RelayClient): InboundSource = RelayInboundSource(relay)

    @Provides
    fun provideServerAckSink(scheduler: PriorityFrameScheduler): ServerAckSink = SchedulerServerAckSink(scheduler)

    @Provides
    @Singleton
    fun provideSyncEngine(
        source: InboundSource,
        opener: InboundEnvelopeOpener,
        applier: InboundApplier,
        syncState: SyncStateDao,
        transaction: DatabaseTransactionRunner,
        acks: ServerAckSink,
        clock: Clock,
        dispatchers: AetherDispatchers,
    ): SyncEngine = SyncEngine(source, opener, applier, syncState, transaction, acks, clock, dispatchers)

    @Provides
    @Singleton
    fun provideReattachCoordinator(relay: RelayClient, outbox: OutboxProcessor, sync: SyncEngine): ReattachCoordinator =
        ReattachCoordinator(relay.session.filterNotNull(), outbox, sync)
}
