package com.aether.core.sync.engine

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.session.Redelivery
import com.aether.core.crypto.session.RedeliveryBatch
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.SyncStateDao
import com.aether.core.database.entity.SyncStateEntity
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.clientFrame
import com.aether.core.proto.wire.syncCursor
import com.aether.core.sync.inbound.InboundApplier
import com.aether.core.sync.inbound.InboundEnvelopeOpener
import com.aether.core.sync.inbound.Opened
import com.google.protobuf.ByteString
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** Inbound relay streams the engine consumes (implemented over `RelayClient`). */
interface InboundSource {
    val deliveries: ReceiveChannel<ServerFrame>
    val syncReplies: ReceiveChannel<ServerFrame>

    suspend fun request(frame: ClientFrame): ServerFrame
}

class RelayInboundSource(private val relay: RelayClient) : InboundSource {
    override val deliveries get() = relay.deliveries
    override val syncReplies get() = relay.syncReplies

    override suspend fun request(frame: ClientFrame): ServerFrame = relay.request(frame)
}

/** Tells the relay that envelopes are durably stored so it deletes their mailbox rows. */
fun interface ServerAckSink {
    fun acknowledge(messageIds: List<ByteString>)
}

/** SERVER_DELIVERY acks ride the scheduler's P2 lane (merged into one `AckBatch` per window). */
class SchedulerServerAckSink(private val scheduler: PriorityFrameScheduler) : ServerAckSink {
    override fun acknowledge(messageIds: List<ByteString>) {
        scheduler.receipt(AckBatch.Kind.SERVER_DELIVERY, ByteString.EMPTY, ByteString.EMPTY, messageIds)
    }
}

data class SyncConfig(
    /** Envelopes per streaming transaction: small enough that no transaction holds the DB for long. */
    val batchSize: Int = 100,
    /** Envelopes requested per `SyncCursor` page (relay maximum 500). */
    val pageSize: Int = 500,
    val replyTimeoutMillis: Long = 60_000L,
)

data class SyncProgress(
    val applied: Long = 0,
    val duplicates: Long = 0,
    val undecryptable: Long = 0,
    /** Decrypted envelopes whose content could not be applied (dropped so they cannot block later batches). */
    val rejected: Long = 0,
    val batches: Long = 0,
    val catchingUp: Boolean = false,
)

/**
 * Phase 069 — delta sync.
 *
 * Deliveries (the relay's catch-up drain on connect, `SyncCursor` pages and live pushes) are opened and written in
 * streaming batches of [SyncConfig.batchSize], each in its own short transaction on the IO dispatcher, so a
 * 10 000-message catch-up never blocks the UI thread or holds the database. Envelopes are acknowledged to the relay
 * (`SERVER_DELIVERY`) only after their batch committed; a crash in between just means a redelivery, which the
 * ULID primary key deduplicates. The mailbox cursor (`stream_pos`) is persisted in `sync_state` and used to page
 * explicitly via [catchUp].
 */
class SyncEngine(
    private val source: InboundSource,
    private val opener: InboundEnvelopeOpener,
    private val applier: InboundApplier,
    private val syncState: SyncStateDao,
    private val transaction: DatabaseTransactionRunner,
    private val acks: ServerAckSink,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val config: SyncConfig = SyncConfig(),
) {
    private val _progress = MutableStateFlow(SyncProgress())
    private val catchUpLock = Mutex()

    @Volatile
    private var pendingReply: CompletableDeferred<ServerFrame>? = null

    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    private val _applied = MutableSharedFlow<List<Opened.Decrypted>>(extraBufferCapacity = APPLIED_BUFFER)

    /** Every committed batch's state-changing envelopes (new messages and operations), for notifications. */
    val applied: SharedFlow<List<Opened.Decrypted>> = _applied.asSharedFlow()

    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { deliveryLoop() }
        launch {
            for (reply in source.syncReplies) pendingReply?.complete(reply)
        }
    }

    private suspend fun deliveryLoop() {
        while (true) {
            val first = source.deliveries.receive()
            val batch = ArrayList<ServerFrame>(config.batchSize).apply { add(first) }
            while (batch.size < config.batchSize) batch += source.deliveries.tryReceive().getOrNull() ?: break
            try {
                processBatch(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Storage trouble (a full disk, an I/O error): nothing was acknowledged, so the relay redelivers the
                // batch on the next connection. Keep receiving rather than ending the loop.
                SafeLogger.e(TAG, e) { "batch not stored; it will be redelivered" }
                delay(STORAGE_RETRY_PAUSE_MS)
            }
            // Let other work (UI-bound flows, receipts) interleave between batches.
            yield()
        }
    }

    /**
     * Opens, stores and acknowledges one batch (via [ackSink], default the relay's P2 lane); also used by the push
     * fetch path with its own short-lived socket. Returns the envelopes that changed local state.
     */
    suspend fun processBatch(frames: List<ServerFrame>, ackSink: ServerAckSink = acks): List<Opened.Decrypted> {
        val envelopes = frames.filter { it.hasDeliver() }.map { it.deliver }
        if (envelopes.isEmpty()) return emptyList()
        // Ratchet state must advance in arrival order: open sequentially. Each plaintext is stashed with the chain state
        // it advanced (Redelivery) until the batch is committed, so a crash before the commit cannot lose it.
        val redelivery = RedeliveryBatch()
        val opened = withContext(dispatchers.default) {
            envelopes.map { envelope ->
                val tag = envelope.id.toByteArray()
                if (tag.size != ENVELOPE_ID_BYTES) return@map opener.open(envelope)
                withContext(Redelivery(tag, redelivery)) { opener.open(envelope) }
            }
        }.flatMap { if (it is Opened.Burst) it.items else listOf(it) }
        val receivedAt = Instant.ofEpochMilli(clock.nowMillis())
        val failed = opened.count { it is Opened.Failed }
        val ordered = applier.order(opened.filterIsInstance<Opened.Decrypted>())
        val (changed, rejected) = withContext(dispatchers.io) { applyIsolated(ordered, receivedAt) }
        val applied = changed.size
        opened.filterIsInstance<Opened.Failed>().forEach { SafeLogger.w(TAG) { "undecryptable envelope: ${it.reason}" } }
        settle(redelivery)
        ackSink.acknowledge(envelopes.map { it.id })
        if (changed.isNotEmpty()) _applied.tryEmit(changed)
        _progress.update {
            it.copy(
                applied = it.applied + applied,
                duplicates = it.duplicates + (opened.size - applied - failed - rejected),
                undecryptable = it.undecryptable + failed,
                rejected = it.rejected + rejected,
                batches = it.batches + 1,
            )
        }
        return changed
    }

    /**
     * Pages through the mailbox from the stored cursor until the relay reports no more envelopes. Returns the number
     * of pages fetched. Safe to call on every reconnect: pages already stored are deduplicated.
     */
    suspend fun catchUp(): Int = catchUpLock.withLock {
        _progress.update { it.copy(catchingUp = true) }
        try {
            var pages = 0
            var cursor = withContext(dispatchers.io) { syncState.get(SyncStateEntity.SCOPE_MAILBOX)?.cursor }.orEmpty()
            do {
                val reply = CompletableDeferred<ServerFrame>()
                pendingReply = reply
                source.request(
                    clientFrame {
                        sync = syncCursor {
                            streamPos = cursor
                            limit = config.pageSize
                        }
                    },
                )
                val page = withTimeout(config.replyTimeoutMillis) { reply.await() }.sync
                pages++
                cursor = page.streamPos
                val at = Instant.ofEpochMilli(clock.nowMillis())
                withContext(dispatchers.io) { syncState.recordSuccess(SyncStateEntity.SCOPE_MAILBOX, cursor, 0L, at) }
            } while (page.hasMore)
            pages
        } finally {
            pendingReply = null
            _progress.update { it.copy(catchingUp = false) }
        }
    }

    /**
     * Applies the batch in one transaction. If an envelope's content makes that throw (a peer's malformed but
     * decryptable message), the batch is applied again one envelope per transaction and the envelopes that still
     * throw are dropped (the count is returned with the changed envelopes): one bad envelope must neither block the rest of the batch nor,
     * left unacknowledged, come back on every connection. Storage failures are not the envelope's fault: they
     * propagate, so nothing is acknowledged and the batch is redelivered.
     */
    private suspend fun applyIsolated(ordered: List<Opened.Decrypted>, receivedAt: Instant): Pair<List<Opened.Decrypted>, Int> =
        try {
            transaction { ordered.filter { applier.apply(it, receivedAt) } } to 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStorageFailure(e)) throw e
            SafeLogger.w(TAG, e) { "batch failed to apply; retrying its envelopes one by one" }
            var rejected = 0
            ordered.filter { item ->
                try {
                    transaction { applier.apply(item, receivedAt) }
                } catch (each: CancellationException) {
                    throw each
                } catch (each: Exception) {
                    if (isStorageFailure(each)) throw each
                    SafeLogger.w(TAG, each) { "envelope rejected: its content cannot be applied" }
                    rejected++
                    false
                }
            } to rejected
        }

    private fun isStorageFailure(e: Exception): Boolean =
        e is IOException || e is SQLiteFullException || e is SQLiteDiskIOException || e is SQLiteDatabaseLockedException

    /** The batch is stored: drop its stashed plaintexts. A failure only leaves them until the stash's own bounds. */
    private suspend fun settle(redelivery: RedeliveryBatch) {
        if (redelivery.isEmpty) return
        try {
            withContext(dispatchers.default) { redelivery.settle() }
        } catch (e: CryptoException) {
            SafeLogger.w(TAG, e) { "redelivery stash not settled" }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "redelivery stash not settled" }
        }
    }

    private companion object {
        const val TAG = "SyncEngine"
        const val ENVELOPE_ID_BYTES = 16
        const val APPLIED_BUFFER = 64
        const val STORAGE_RETRY_PAUSE_MS = 5_000L
    }
}
