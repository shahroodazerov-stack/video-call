package com.aether.core.sync.di

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.prekey.PreKeyServerApi
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.nqe.NetworkPolicy
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.nqe.ReceiptMode
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.fanout.SenderKeyFanOutSealer
import com.aether.core.sync.outbox.OutboundEnvelopeSealer
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.OutboxTransport
import com.aether.core.sync.outbox.SchedulerOutboxTransport
import com.aether.core.sync.outbox.SessionEnvelopeSealer
import com.aether.core.sync.prekey.HttpPreKeyServerApi
import com.aether.core.sync.prekey.PreKeyBundleSource
import com.aether.core.sync.prekey.SessionBootstrapper
import com.aether.core.sync.sealed.SealedSenderEnvelopes
import com.aether.core.sync.transparency.KeyTransparencyMonitor
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.Instant
import javax.inject.Singleton

/** Network-backed implementations of crypto's server interfaces. */
@Module
@InstallIn(SingletonComponent::class)
abstract class PreKeyApiModule {
    @Binds
    abstract fun bindPreKeyServerApi(impl: HttpPreKeyServerApi): PreKeyServerApi

    @Binds
    abstract fun bindPreKeyBundleSource(impl: HttpPreKeyServerApi): PreKeyBundleSource

    companion object {
        @Provides
        @Singleton
        fun provideHttpPreKeyServerApi(http: AuthenticatedHttp): HttpPreKeyServerApi = HttpPreKeyServerApi(http)
    }
}

/**
 * Outbox wiring. Call `OutboxProcessor.start(scope)` from the app's process scope (after `RelayClient.start` and
 * `PriorityFrameScheduler.start`).
 */
@Module
@InstallIn(SingletonComponent::class)
object OutboxModule {
    @Provides
    fun provideSealer(
        sessions: SessionManager,
        devices: DeviceDao,
        credentials: DeviceCredentials,
        compressor: ZstdDictionaryCompressor,
        senderKeys: SenderKeyDistributor,
        sealedSender: SealedSenderEnvelopes,
        transparency: KeyTransparencyMonitor,
        bootstrapper: SessionBootstrapper,
    ): OutboundEnvelopeSealer = SenderKeyFanOutSealer(
        SessionEnvelopeSealer(sessions, devices, credentials, compressor, sealedSender, transparency, bootstrapper::isUnreachable),
        senderKeys,
        credentials,
        compressor,
        bootstrapper::isUnreachable,
    )

    @Provides
    @Singleton
    fun provideDeliveryKeyDirectory(): com.aether.core.sync.outbox.DeliveryKeyDirectory =
        com.aether.core.sync.outbox.DeliveryKeyDirectory()

    @Provides
    fun provideOutboxTransport(
        scheduler: PriorityFrameScheduler,
        pool: com.aether.core.network.stealth.BridgePool,
        stealth: com.aether.core.network.transport.StealthConnector,
        deliveryKeys: com.aether.core.sync.outbox.DeliveryKeyDirectory,
        clock: Clock,
    ): OutboxTransport = com.aether.core.sync.outbox.StealthOutboxTransport(
        delegate = SchedulerOutboxTransport(scheduler),
        pool = pool,
        stealth = stealth,
        deliveryKeys = deliveryKeys,
        nowMillis = clock::nowMillis,
    )

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun provideOutboxProcessor(
        transaction: DatabaseTransactionRunner,
        outbox: OutboxDao,
        messages: MessageDao,
        hlc: HybridLogicalClock,
        sealer: OutboundEnvelopeSealer,
        transport: OutboxTransport,
        clock: Clock,
        dispatchers: AetherDispatchers,
        estimator: NetworkQualityEstimator,
        relay: RelayClient,
        devices: DeviceDao,
        bootstrapper: SessionBootstrapper,
    ): OutboxProcessor = OutboxProcessor(
        transaction = transaction,
        outbox = outbox,
        messages = messages,
        hlc = hlc,
        sealer = sealer,
        transport = transport,
        clock = clock,
        dispatchers = dispatchers,
        receiptDelayMillis = {
            when (val mode = NetworkPolicy.of(estimator.profile.value).messaging.receipts) {
                is ReceiptMode.Batched -> mode.intervalMillis
                ReceiptMode.Immediate, ReceiptMode.Deferred -> 0L
            }
        },
        scarce = { estimator.scarce() },
        replyBudget = estimator::relayBudgetMillis,
        segmentedRelay = { relay.session.value?.connection?.negotiatedProtocol == "aether-relay/1" },
        dedicatedRelay = {
            val connection = relay.session.value?.connection
            connection?.dedicatedQuic == true || connection?.negotiatedProtocol == "aether-relay/1"
        },
        watchReplies = { relay.session.value?.watchReplies() },
        linkUp = { relay.session.value?.isOpen == true },
        onDeviceGone = { devices.revoke(it.userId, it.deviceId, Instant.ofEpochMilli(clock.nowMillis())) },
        discoverDevices = bootstrapper::discover,
    )
}
