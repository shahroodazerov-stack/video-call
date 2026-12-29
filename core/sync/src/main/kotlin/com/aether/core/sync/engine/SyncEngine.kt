package com.aether.core.sync.engine

import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.session.Redelivery
import com.aether.core.crypto.session.RedeliveryBatch
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.HandledEnvelopeDao
import com.aether.core.database.dao.SyncStateDao
import com.aether.core.database.entity.HandledEnvelopeEntity
import com.aether.core.database.entity.SyncStateEntity
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.clientFrame
import com.aether.core.proto.wire.syncCursor
import com.aether.core.sync.inbound.InboundApplier
import com.aether.core.sync.inbound.InboundEnvelopeOpener
import com.aether.core.sync.inbound.Opened
import com.google.protobuf.ByteString
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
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

/** What a stored batch leads to; both run inside the batch's transaction, so neither can be lost or happen twice. */
interface BatchFollowUps {
    /** Every envelope that was opened, whether or not it changed anything. */
    suspend fun stored(items: List<Opened.Decrypted>)

    /** Every envelope that could not be opened. */
    suspend fun unreadable(items: List<Opened.Failed>, at: Instant)

    companion object {
        val NONE = object : BatchFollowUps {
            override suspend fun stored(items: List<Opened.Decrypted>) = Unit

            override suspend fun unreadable(items: List<Opened.Failed>, at: Instant) = Unit
        }
    }
}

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
    /** What follows from a batch, written in the transaction that stores it. */
    private val followUps: BatchFollowUps = BatchFollowUps.NONE,
    /** Envelopes already dealt with (null = redeliveries are told apart by message id only). */
    private val handled: HandledEnvelopeDao? = null,
) {
    private val _progress = MutableStateFlow(SyncProgress())
    private val catchUpLock = Mutex()
    private val inWork = AtomicInteger()

    @Volatile
    private var pendingReply: CompletableDeferred<ServerFrame>? = null

    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    /** False while a batch is being opened or stored. */
    val isIdle: Boolean get() = inWork.get() == 0

    private val _applied = MutableSharedFlow<List<Opened.Decrypted>>(extraBufferCapacity = APPLIED_BUFFER)

    /** Every committed batch's state-changing envelopes (new messages and operations), for notifications. */
    val applied: SharedFlow<List<Opened.Decrypted>> = _applied.asSharedFlow()

    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { deliveryLoop() }
        launch { forgetOldEnvelopes() }
        launch {
            for (reply in source.syncReplies) pendingReply?.complete(reply)
        }
    }

    private suspend fun forgetOldEnvelopes() {
        try {
            withContext(dispatchers.io) { handled?.prune(Instant.ofEpochMilli(clock.nowMillis() - HANDLED_KEEP_MS)) }
        } catch (e: SQLException) {
            SafeLogger.w(TAG, e) { "old envelope records not pruned" }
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
     * Opens, stores and acknowledges one batch (via [ackSink], default the relay's P2 lane). Returns the envelopes that
     * changed local state.
     */
    suspend fun processBatch(frames: List<ServerFrame>, ackSink: ServerAckSink = acks): List<Opened.Decrypted> {
        inWork.incrementAndGet()
        try {
            return openAndStore(frames, ackSink)
        } finally {
            inWork.decrementAndGet()
        }
    }

    /** Nearby has no relay-stamped sender or mailbox. Only a matching authenticated peer may commit. */
    internal suspend fun processNearby(envelope: EncryptedMessage, accepts: suspend (Opened.Decrypted) -> Boolean) {
        if (envelope.id.size() != ENVELOPE_ID_BYTES || envelope.serverTs != 0L) return
        inWork.incrementAndGet()
        try {
            if (envelope.id in repeatedAmong(listOf(envelope))) return
            storeNext(ArrayDeque(listOf(envelope)), {}, accepts)
        } finally {
            inWork.decrementAndGet()
        }
    }

    private suspend fun openAndStore(frames: List<ServerFrame>, ackSink: ServerAckSink): List<Opened.Decrypted> {
        val delivered = frames.filter { it.hasDeliver() }.map { it.deliver }
        if (delivered.isEmpty()) return emptyList()
        val repeated = repeatedAmong(delivered)
        if (repeated.isNotEmpty()) {
            ackSink.acknowledge(delivered.map { it.id }.filter { it in repeated })
            _progress.update { it.copy(duplicates = it.duplicates + repeated.size) }
        }
        val waiting = ArrayDeque(delivered.filter { it.id !in repeated })
        val changed = mutableListOf<Opened.Decrypted>()
        while (waiting.isNotEmpty()) changed += storeNext(waiting, ackSink)
        return changed
    }

    /**
     * Takes from [waiting] what can be opened under the group memberships stored so far: everything up to and including
     * the next group event. Whoever that event adds may have written what follows it, and is refused until it is stored.
     */
    private suspend fun storeNext(
        waiting: ArrayDeque<EncryptedMessage>,
        ackSink: ServerAckSink,
        nearby: (suspend (Opened.Decrypted) -> Boolean)? = null,
    ): List<Opened.Decrypted> {
        val envelopes = mutableListOf<EncryptedMessage>()
        // Ratchet state must advance in arrival order: open sequentially. Each plaintext is stashed with the chain state
        // it advanced (Redelivery) until the batch is committed, so a crash before the commit cannot lose it.
        val redelivery = RedeliveryBatch()
        val opened = withContext(dispatchers.default) {
            buildList {
                do {
                    val envelope = waiting.removeFirst().also { envelopes += it }
                    val result = open(envelope, redelivery)
                    if (result is Opened.Burst) addAll(result.items) else add(result)
                } while (waiting.isNotEmpty() && !(result is Opened.Decrypted && result.content.hasGroupEvent()))
            }
        }
        // Do not mark a failed or misdirected nearby transfer handled. Its legitimate
        // relay copy must remain eligible for normal redelivery after reconnection.
        if (nearby != null && !matchesPeer(opened, nearby)) return emptyList()
        val receivedAt = Instant.ofEpochMilli(clock.nowMillis())
        val unreadable = opened.filterIsInstance<Opened.Failed>()
        unreadable.forEach { SafeLogger.w(TAG) { "undecryptable envelope: ${it.reason}" } }
        val failed = unreadable.size
        val batch = Batch(applier.order(opened.filterIsInstance<Opened.Decrypted>()), unreadable, envelopes.mapNotNull(::idOf), receivedAt)
        val (changed, rejected) = withContext(dispatchers.io) { store(batch) }
        val applied = changed.size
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

    private suspend fun matchesPeer(opened: List<Opened>, accepts: suspend (Opened.Decrypted) -> Boolean): Boolean =
        opened.isNotEmpty() && opened.all { it is Opened.Decrypted && accepts(it) }

    private suspend fun open(envelope: EncryptedMessage, redelivery: RedeliveryBatch): Opened {
        val tag = envelope.id.toByteArray()
        if (tag.size != ENVELOPE_ID_BYTES) return opener.open(envelope)
        return withContext(Redelivery(tag, redelivery)) { opener.open(envelope) }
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

    private class Batch(
        val ordered: List<Opened.Decrypted>,
        val unreadable: List<Opened.Failed>,
        val envelopes: List<Ulid>,
        val receivedAt: Instant,
    )

    private fun idOf(envelope: EncryptedMessage): Ulid? =
        envelope.id.takeIf { it.size() == ENVELOPE_ID_BYTES }?.let { Ulid.fromBytes(it.toByteArray()) }

    /** Envelopes of an earlier batch whose acknowledgement never reached the relay. */
    private suspend fun repeatedAmong(envelopes: List<EncryptedMessage>): Set<ByteString> {
        val dao = handled ?: return emptySet()
        val ids = envelopes.mapNotNull(::idOf)
        return withContext(dispatchers.io) { ids.chunked(QUERY_IDS).flatMap { dao.handledAmong(it) } }.map { it.toByteString() }.toSet()
    }

    /** The last step of a batch's transaction: what follows from it, and that its envelopes are done with. */
    private suspend fun conclude(batch: Batch) {
        followUps.stored(batch.ordered)
        followUps.unreadable(batch.unreadable, batch.receivedAt)
        handled?.record(batch.envelopes.map { HandledEnvelopeEntity(it, batch.receivedAt) })
    }

    /**
     * Applies the batch in one transaction. If an envelope's content makes that throw (a peer's malformed but
     * decryptable message), the batch is applied again one envelope per transaction and the envelopes that still
     * throw are dropped (the count is returned with the changed envelopes): one bad envelope must neither block the rest of the batch nor,
     * left unacknowledged, come back on every connection. Storage failures are not the envelope's fault: they
     * propagate, so nothing is acknowledged and the batch is redelivered.
     */
    private suspend fun store(batch: Batch): Pair<List<Opened.Decrypted>, Int> =
        if (batch.envelopes.isEmpty() && batch.ordered.isEmpty()) emptyList<Opened.Decrypted>() to 0 else applyAll(batch)

    private suspend fun applyAll(batch: Batch): Pair<List<Opened.Decrypted>, Int> =
        try {
            transaction { batch.ordered.filter { applier.apply(it, batch.receivedAt) }.also { conclude(batch) } } to 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStorageFailure(e)) throw e
            SafeLogger.w(TAG, e) { "batch failed to apply; retrying its envelopes one by one" }
            var rejected = 0
            val changed = batch.ordered.filter { item ->
                try {
                    transaction { applier.apply(item, batch.receivedAt) }
                } catch (each: CancellationException) {
                    throw each
                } catch (each: Exception) {
                    if (isStorageFailure(each)) throw each
                    SafeLogger.w(TAG, each) { "envelope rejected: its content cannot be applied" }
                    rejected++
                    false
                }
            }
            transaction { conclude(batch) }
            changed to rejected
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

        /** SQLite allows 999 bound values on older Android versions. */
        const val QUERY_IDS = 500

        /** An envelope the relay still repeats after this long is handled by its message id. */
        const val HANDLED_KEEP_MS = 14L * 24 * 60 * 60_000
    }
}
