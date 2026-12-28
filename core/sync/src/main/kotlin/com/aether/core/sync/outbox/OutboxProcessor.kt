package com.aether.core.sync.outbox

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.UntrustedIdentityException
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageBundle
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ackBatch
import com.aether.core.proto.wire.clientFrame
import com.aether.core.sync.crdt.HybridLogicalClock
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class OutboxConfig(
    val batchSize: Int = 64,
    val baseRetryMillis: Long = 1_000L,
    val maxRetryMillis: Long = 5 * 60_000L,
    /** An unanswered send is abandoned (and retried later, server-deduplicated) after this long. */
    val sendTimeoutMillis: Long = 90_000L,
    /** Seal consecutive ready messages to the same recipients as one [EnvelopeBurst] (backlog flushes). */
    val bursts: Boolean = true,
)

/** Error codes recorded in `OutboxEntity.lastErrorCode` (machine-readable, never content). */
object OutboxErrors {
    const val NO_SESSION = "NO_SESSION"
    const val NO_DEVICES = "NO_DEVICES"
    const val TIMEOUT = "TIMEOUT"
    const val IO = "IO"
    const val CORRUPT = "CORRUPT_PAYLOAD"

    /** A recipient's identity key changed after it had been verified: held until the user accepts the new one. */
    const val UNTRUSTED_IDENTITY = "UNTRUSTED_IDENTITY"

    /** The relay does not know one of the recipient's devices any more: sealed again without it at once. */
    const val DEVICE_GONE = "DEVICE_GONE"

    /** Sealing failed in the crypto layer (for example a damaged session); retried with backoff. */
    const val CRYPTO = "CRYPTO"
}

/**
 * Phase 068 — the durable outgoing pipeline.
 *
 * Every outgoing message, reaction, edit, revoke, poll vote and receipt is written to `outbox` with a monotonic ULID
 * **before** any network I/O, in the same transaction as its local effect ([enqueueMessage] / [enqueue]). The
 * processor drains rows by lane then ULID, seals them at send time, sends them through the priority scheduler and
 * deletes a row only once the relay acknowledged every envelope (`ServerReceipt`). The envelope id is the
 * idempotency key the relay's mailbox deduplicates on, so a retry after a lost acknowledgement is delivered exactly
 * once.
 */
class OutboxProcessor(
    private val transaction: DatabaseTransactionRunner,
    private val outbox: OutboxDao,
    private val messages: MessageDao,
    /** Mints every row id: one clock orders messages and operations consistently (see `HybridLogicalClock`). */
    private val hlc: HybridLogicalClock,
    private val sealer: OutboundEnvelopeSealer,
    private val transport: OutboxTransport,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    /** Current P2 receipt batching window (from `NetworkPolicy`); receipts wait this long to merge. */
    private val receiptDelayMillis: () -> Long = { 0L },
    private val config: OutboxConfig = OutboxConfig(),
    private val random: Random = Random.Default,
    /**
     * Whether a relay session is attached. While it is not, rows stay QUEUED instead of being sealed ahead of time
     * (sealing advances ratchets and freezes burst composition); the attach (`ReattachCoordinator`) wakes the loop.
     */
    private val linkUp: () -> Boolean = { true },
    /** The relay does not know this device any more (it was unlinked): the next seal must leave it out. */
    private val onDeviceGone: (suspend (DeviceAddress) -> Unit)? = null,
    private val scarce: () -> Boolean = { false },
    private val replyBudget: (Int, Long) -> Long = { _, baseline -> baseline },
    private val segmentedRelay: () -> Boolean = { false },
    private val dedicatedRelay: () -> Boolean = { false },
    private val watchReplies: () -> (() -> Boolean)? = { null },
    /** The relay counted this many devices for a recipient: returns those of them we did not know yet. */
    private val discoverDevices: suspend (userId: String, count: Int) -> List<DeviceAddress> = { _, _ -> emptyList() },
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val recentReads = RecentReadReceipts(clock)
    private val companionWake = Channel<Unit>(Channel.CONFLATED)
    private val drainLock = Mutex()
    private val _sessionsNeeded =
        MutableSharedFlow<List<DeviceAddress>>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Devices that need a prekey-bundle fetch before queued sends can be sealed. */
    val sessionsNeeded: SharedFlow<List<DeviceAddress>> = _sessionsNeeded.asSharedFlow()

    /** Pending + in-flight + retrying rows (the "n queued" badge). */
    val pendingCount: Flow<Int> get() = outbox.observePendingCount()

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    // ---------------------------------------------------------------------------------------------------------
    // Enqueue API
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Persists an outgoing chat message and its outbox row atomically. [content] is the serialized `Content`;
     * the relay message id is the message's own ULID. A future [deliverAt] makes it a scheduled send.
     */
    suspend fun enqueueMessage(
        bundle: MessageBundle,
        recipients: List<String>,
        content: ByteArray,
        groupId: Ulid? = null,
        flags: Int = 0,
        deliverAt: Instant? = null,
        senderKeyDistribution: Ulid? = groupId,
    ): Ulid {
        val message = bundle.message
        val payload = OutboxPayload.Envelope(message.id, recipients, content, groupId, flags, senderKeyDistribution = senderKeyDistribution)
        val entry = entry(
            kind = OutboxKind.MESSAGE,
            priority = OutboxPriority.P1_TEXT_MESSAGES,
            chatId = message.chatId,
            target = message.id,
            payload = payload,
            idempotencyKey = "msg:${message.id}",
            notBefore = deliverAt,
        )
        withContext(dispatchers.io) { messages.insertOutgoing(bundle, entry) }
        wake()
        return entry.id
    }

    /**
     * Builds an outbox row for a non-message operation (reaction, edit, revoke, vote, checklist op, pin...). Insert it
     * with [enqueue], inside the caller's transaction that applies the local effect.
     *
     * Group traffic ([groupId] set) is Sender-Key encrypted once and fanned out by the relay unless
     * [senderKeyDistribution] is overridden (`null` forces pairwise envelopes, e.g. for membership snapshots).
     */
    fun newOperation(
        kind: OutboxKind,
        chatId: Ulid?,
        targetMessageId: Ulid?,
        recipients: List<String>,
        content: ByteArray,
        groupId: Ulid? = null,
        flags: Int = 0,
        priority: OutboxPriority = OutboxPriority.P1_TEXT_MESSAGES,
        operationId: Ulid = hlc.nextOperationId(),
        senderKeyDistribution: Ulid? = groupId,
        expiresAt: Instant? = null,
    ): OutboxEntity {
        val id = operationId
        return entry(
            kind = kind,
            priority = priority,
            chatId = chatId,
            target = targetMessageId,
            payload = OutboxPayload.Envelope(
                id,
                recipients,
                content,
                groupId,
                flags,
                senderKeyDistribution = senderKeyDistribution,
                expiresAtMillis = expiresAt?.toEpochMilli() ?: 0L,
            ),
            idempotencyKey = "op:$id",
            id = id,
        )
    }

    /** Builds a row that sends [content] again to one device, under a new envelope id. */
    fun newResend(recipient: String, device: Int, content: ByteArray, groupId: Ulid?, flags: Int): OutboxEntity {
        val id = hlc.nextOperationId()
        val payload = OutboxPayload.Envelope(id, listOf(recipient), content, groupId, flags, selfSync = false, onlyDevice = device)
        return entry(OutboxKind.RESEND, OutboxPriority.P1_TEXT_MESSAGES, null, null, payload, "resend:$id", id = id)
    }

    /** Inserts a row built by [newOperation]; returns false if its idempotency key is already queued. */
    suspend fun enqueue(entry: OutboxEntity): Boolean {
        val inserted = withContext(dispatchers.io) { outbox.enqueueIfAbsent(entry) }
        if (inserted) wake()
        return inserted
    }

    /**
     * Takes back a message that is being deleted for everyone: its queued send is dropped, so it is not retried after
     * the delete. Returns `true` if it never left this device, when there is nothing to tell the recipients. Call it
     * inside the transaction that deletes the message.
     */
    suspend fun withdraw(messageId: Ulid): Boolean {
        val unsent = neverSent(messageId)
        outbox.cancel(messageId, OutboxKind.MESSAGE)
        return unsent
    }

    /**
     * Puts an edit into the message's queued send, so a send or retry still to come carries the new text even if it
     * arrives after the edit operation. Returns `true` if the message never left this device. Call it inside the
     * transaction that applies the edit.
     */
    suspend fun amend(messageId: Ulid, text: String): Boolean {
        val unsent = neverSent(messageId)
        outbox.forMessage(messageId, OutboxKind.MESSAGE).forEach { row ->
            val envelope = decode(row) as? OutboxPayload.Envelope ?: return@forEach
            val content = Content.parseFrom(envelope.content).toBuilder().setText(text).build().toByteArray()
            outbox.setPayload(row.id, OutboxPayload.encode(envelope.withContent(content)).toImmutableBytes(), now())
        }
        return unsent
    }

    private suspend fun neverSent(messageId: Ulid): Boolean {
        val message = messages.get(messageId) ?: return false
        return message.isOutgoing &&
            (message.status == MessageStatus.QUEUED || message.status == MessageStatus.FAILED) &&
            outbox.forMessage(messageId, OutboxKind.MESSAGE).all { it.attempts == 0 }
    }

    /** Queues end-to-end receipts; they wait out the current P2 batching window so a burst merges into one frame. */
    suspend fun enqueueReceipt(kind: AckBatch.Kind, chatId: Ulid, senderUser: Ulid, messageIds: List<Ulid>): Boolean {
        if (messageIds.isEmpty()) return false
        val outboxKind = when (kind) {
            AckBatch.Kind.READ, AckBatch.Kind.PLAYED -> OutboxKind.READ_RECEIPT
            else -> OutboxKind.DELIVERY_RECEIPT
        }
        val unseen = if (kind == AckBatch.Kind.READ) {
            recentReads.remaining(chatId, senderUser, messageIds)
        } else {
            messageIds
        }
        if (unseen.isEmpty()) return false
        val sorted = unseen.distinct().sorted()
        // Two overlapping batches can have equal endpoints and cardinality but different interior IDs.
        val digest = MessageDigest.getInstance("SHA-256")
        sorted.forEach { digest.update(it.toBytes()) }
        val batchKey = Base64.getEncoder().encodeToString(digest.digest())
        val entry = entry(
            kind = outboxKind,
            priority = OutboxPriority.P2_RECEIPTS_AND_PRESENCE,
            chatId = null,
            target = sorted.first(),
            payload = OutboxPayload.Receipt(kind.number, chatId, senderUser, sorted),
            idempotencyKey = "rcpt:${kind.number}:$chatId:$senderUser:$batchKey",
            notBefore = Instant.ofEpochMilli(clock.nowMillis() + if (scarce()) 0L else receiptDelayMillis()),
        )
        return enqueue(entry)
    }

    private fun entry(
        kind: OutboxKind,
        priority: OutboxPriority,
        chatId: Ulid?,
        target: Ulid?,
        payload: OutboxPayload,
        idempotencyKey: String,
        notBefore: Instant? = null,
        id: Ulid = hlc.nextOperationId(),
    ): OutboxEntity {
        val now = now()
        return OutboxEntity(
            id = id,
            kind = kind,
            priority = priority,
            chatId = chatId,
            targetMessageId = target,
            payload = OutboxPayload.encode(payload).toImmutableBytes(),
            idempotencyKey = idempotencyKey,
            nextAttemptAt = notBefore?.takeIf { it.isAfter(now) } ?: now,
            createdAt = now,
            updatedAt = now,
        )
    }

    // ---------------------------------------------------------------------------------------------------------
    // Processing
    // ---------------------------------------------------------------------------------------------------------

    /** Signals that rows may be ready (new row, link regained, session established). */
    fun wake() {
        wake.trySend(Unit)
        companionWake.trySend(Unit)
    }

    /** Link regained: retry everything now rather than waiting out backoff. */
    suspend fun expedite() {
        withContext(dispatchers.io) { outbox.expediteAll(now()) }
        wake()
    }

    /**
     * Runs the processor until [scope] ends. Rows left IN_FLIGHT by a previous process are re-queued first (the relay
     * deduplicates the resend).
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        withContext(dispatchers.io) { outbox.resetInFlight(now()) }
        while (true) {
            if (!linkUp()) {
                wake.receive()
                continue
            }
            try {
                drain()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A bug in one row's handling must not stop the pipeline: drain() requeued what was claimed, try again later.
                SafeLogger.e(TAG, e) { "outbox pass failed" }
                withTimeoutOrNull(FAILED_PASS_PAUSE_MS) { wake.receive() }
                continue
            }
            val next = withContext(dispatchers.io) { outbox.nextAttemptAt() }
            val waitMillis = next?.let { (it.toEpochMilli() - clock.nowMillis()).coerceAtLeast(MIN_WAIT_MS) }
            if (waitMillis == null) wake.receive() else withTimeoutOrNull(waitMillis) { wake.receive() }
        }
    }

    /** Sends every row that is ready now (also used by the WorkManager flush). Returns rows completed. */
    suspend fun drain(): Int = drainLock.withLock {
        if (!linkUp()) return@withLock 0
        var completed = 0
        try {
            var batch = claim()
            while (batch.isNotEmpty()) {
                completed += processWithReceipt(batch)
                batch = claim()
            }
        } catch (e: Exception) {
            // What was claimed goes back, or it would wait for the next start of the app. The relay deduplicates what
            // had already left.
            withContext(NonCancellable + dispatchers.io) { outbox.resetInFlight(now()) }
            // WorkManager stops a running flush whenever the queue changes: the processor carries on at once.
            if (e is CancellationException) wake()
            throw e
        }
        completed
    }

    /** Local handoff never deletes the relay row or manufactures delivery status. */
    suspend fun offerLocal(
        chat: Ulid,
        peer: String,
        send: suspend (OutboxPayload.Envelope) -> Boolean,
    ): Boolean = drainLock.withLock {
        if (linkUp()) return@withLock false
        val row = outbox.ready(now(), config.batchSize).firstOrNull { it.chatId == chat } ?: return@withLock false
        val envelope = decode(row) as? OutboxPayload.Envelope ?: return@withLock false
        if (row.kind != OutboxKind.MESSAGE || envelope.recipients != listOf(peer) ||
            envelope.groupId != null || envelope.envelopeId != row.targetMessageId
        ) {
            return@withLock false
        }
        val message = messages.get(envelope.envelopeId) ?: return@withLock false
        if (message.type != MessageType.TEXT || message.isRevoked || message.isViewOnce || message.replyToMessageId != null) {
            return@withLock false
        }
        if (message.expiresAt?.isAfter(now()) == false || message.chatId != chat) return@withLock false
        if (message.body.isNullOrBlank() || !message.isOutgoing || message.status != MessageStatus.QUEUED) return@withLock false
        if (outbox.reserveLocal(row.id, row.payload, now()) != 1) return@withLock false
        try {
            send(envelope)
        } finally {
            withContext(NonCancellable + dispatchers.io) { outbox.scheduleRetry(row.id, now(), null, now()) }
            wake()
        }
    }

    private suspend fun claim(): List<OutboxEntity> = withContext(dispatchers.io) {
        val time = now()
        val constrained = scarce()
        // Select and reserve one compatible unit under the same database snapshot.
        // Never wait for a batch or pull an urgent item into a larger envelope.
        transaction {
            val urgent = outbox.preferredCheckIn(time)
            if (!constrained && urgent == null) return@transaction outbox.claim(time, config.batchSize)
            val segmented = constrained && segmentedRelay()
            val maxItems = if (segmented) STREAM_ITEMS else CONTACT_ITEMS
            val limit = if (constrained) minOf(config.batchSize, maxItems) else config.batchSize
            val ready = outbox.ready(time, limit)
            val first = ready.firstOrNull() ?: return@transaction emptyList()
            if (constrained && isReceipt(first)) {
                val next = preferredReceipt(first, time)
                check(outbox.reserveLocal(next.id, next.payload, time) == 1)
                return@transaction listOf(checkNotNull(outbox.get(next.id)))
            }
            // The estimator can still look healthy on the first send after restart.
            val beforeUrgent = ready.takeWhile { it.idempotencyKey != urgent }
            val count = when {
                beforeUrgent.isEmpty() -> 1
                !constrained -> beforeUrgent.size
                first.kind != OutboxKind.MESSAGE -> 1
                else -> contactCount(beforeUrgent, if (segmented) STREAM_CONTENT_BYTES else CONTACT_CONTENT_BYTES)
            }
            outbox.claim(time, count)
        }
    }

    private fun contactContent(first: OutboxEntity, row: OutboxEntity): ByteArray? {
        if (row.kind != OutboxKind.MESSAGE || row.chatId != first.chatId || row.attempts != first.attempts) return null
        if (row.attempts == 0 && row.nextAttemptAt > row.createdAt) return null
        if (row.attempts > 0 && row.lastErrorCode !in setOf(OutboxErrors.IO, OutboxErrors.TIMEOUT)) return null
        val payload = decode(row) as? OutboxPayload.Envelope ?: return null
        return payload.content.takeIf {
            payload.onlyDevice == 0 && payload.senderKeyDistribution == null &&
                payload.deliverAtMillis == 0L && payload.groupId == null && payload.recipients.size == 1
        }
    }

    private fun contactCount(ready: List<OutboxEntity>, maxBytes: Int): Int {
        val first = ready.first()
        if (!config.bursts || first.chatId == null) return 1
        val contents = mutableListOf<ByteArray>()
        for (row in ready) {
            val content = contactContent(first, row) ?: break
            if (EnvelopeBurst.encodedSize(contents + content) > maxBytes) break
            contents.add(content)
        }
        if (contents.size < 2) return 1
        // Use exactly the existing route, expiry, sync and flag compatibility rules.
        return units(ready.take(contents.size)).first().members.size
    }

    private sealed interface Prepared {
        /** Outbox rows settled by this unit's outcome (several for a burst). */
        val members: List<OutboxEntity>

        class Frames(
            override val members: List<OutboxEntity>,
            val frames: List<ClientFrame>,
            val envelope: OutboxPayload.Envelope? = null,
        ) : Prepared

        class Failed(override val members: List<OutboxEntity>, val code: String, val permanent: Boolean) : Prepared
    }

    /** One sealing unit: a single row, or a run of rows merged into a burst envelope. `null` payload = corrupt row. */
    private class SealUnit(val members: List<OutboxEntity>, val payload: OutboxPayload?)

    /** A stalled read update cannot hold a delivery confirmation or interactive text behind its reply. */
    private suspend fun processWithReceipt(batch: List<OutboxEntity>): Int = coroutineScope {
        if (!scarce() || (batch.size > 1 && units(batch).size != 1)) return@coroutineScope process(batch)
        // A null key owns the single ordinary lane. One request per receipt class at most.
        val active = mutableMapOf<OutboxKind?, Deferred<Int>>()
        fun launchClaim(rows: List<OutboxEntity>) {
            val lane = rows.first().takeIf(::isReceipt)?.kind
            check(lane !in active)
            active[lane] = async(start = CoroutineStart.UNDISPATCHED) { process(rows) }
        }
        launchClaim(batch)
        var completed = 0
        while (active.isNotEmpty() && linkUp() && scarce()) {
            val row = if (active.values.any { it.isCompleted }) null else claimCompanion(active.keys)
            if (row != null) {
                launchClaim(listOf(row))
            } else {
                val result = select<Pair<OutboxKind?, Int>?> {
                    active.forEach { (lane, task) -> task.onAwait { lane to it } }
                    companionWake.onReceive { null }
                }
                if (result != null) {
                    active.remove(result.first)
                    completed += result.second
                }
            }
        }
        completed + active.values.sumOf { it.await() }
    }

    private fun isReceipt(row: OutboxEntity): Boolean = row.kind in RECEIPT_KINDS

    // Avoid leaving a new delivery confirmation behind several overlapping read ranges.
    // Once the oldest due read has waited a full retry window, restore FIFO.
    private suspend fun preferredReceipt(first: OutboxEntity, time: Instant): OutboxEntity {
        if (first.kind == OutboxKind.DELIVERY_RECEIPT || first.createdAt <= time.minusMillis(MAX_RETRY_REPLY_MS)) {
            return first
        }
        return outbox.dueOfKind(time, OutboxKind.DELIVERY_RECEIPT, 1)
            .firstOrNull { it.priority == first.priority } ?: first
    }

    private suspend fun claimCompanion(active: Set<OutboxKind?>): OutboxEntity? = withContext(dispatchers.io) {
        val time = now()
        val ordinary = if (null !in active) outbox.ready(time, 1).firstOrNull()?.takeUnless(::isReceipt) else null
        val row = ordinary ?: when {
            OutboxKind.DELIVERY_RECEIPT in active -> null
            OutboxKind.READ_RECEIPT in active -> outbox.dueOfKind(time, OutboxKind.DELIVERY_RECEIPT, 1).firstOrNull()
            else -> outbox.firstDueOfKinds(time, RECEIPT_KINDS)?.let { preferredReceipt(it, time) }
        } ?: return@withContext null
        if (outbox.reserveLocal(row.id, row.payload, time) == 0) return@withContext null
        outbox.get(row.id)
    }

    // The first row already owns the receipt lane. Merge only due rows for the
    // identical route and ACK kind. No batching delay, payload rewrite or early deletion.
    private suspend fun receiptUnit(first: OutboxEntity): SealUnit {
        val payload = decode(first)
        if (payload !is OutboxPayload.Receipt || payload.messageIds.size >= CONTACT_ACK_IDS) {
            return SealUnit(listOf(first), payload)
        }
        return withContext(dispatchers.io) {
            transaction {
                val time = now()
                val ids = payload.messageIds.toMutableSet()
                val members = mutableListOf(first)
                for (row in outbox.dueOfKind(time, first.kind, CONTACT_ACK_ROWS)) {
                    val candidate = decode(row) as? OutboxPayload.Receipt ?: continue
                    if (row.priority != first.priority || !payload.sameRoute(candidate)) continue
                    val merged = ids + candidate.messageIds
                    if (merged.size > CONTACT_ACK_IDS) break
                    check(outbox.reserveLocal(row.id, row.payload, time) == 1)
                    members.add(checkNotNull(outbox.get(row.id)))
                    ids.addAll(candidate.messageIds)
                }
                SealUnit(members, OutboxPayload.Receipt(payload.kind, payload.chatId, payload.senderUser, ids.sorted()))
            }
        }
    }

    private fun OutboxPayload.Receipt.sameRoute(other: OutboxPayload.Receipt): Boolean =
        kind == other.kind && chatId == other.chatId && senderUser == other.senderUser

    private suspend fun process(batch: List<OutboxEntity>): Int {
        val prepared = if (batch.size == 1 && isReceipt(batch.first()) && scarce()) {
            listOf(prepare(receiptUnit(batch.first())))
        } else {
            units(batch).map { prepare(it) }
        }
        val messageTargets = batch.filter { it.kind == OutboxKind.MESSAGE }.mapNotNull { it.targetMessageId }
        if (messageTargets.isNotEmpty()) {
            withContext(dispatchers.io) { messageTargets.forEach { messages.advanceDeliveryStatus(it, MessageStatus.SENDING) } }
        }
        val replies = coroutineScope {
            prepared.map { item ->
                if (item !is Prepared.Frames) return@map null
                // UNDISPATCHED: each send enters the scheduler queue before the next row's, preserving ULID order.
                item.frames.map { frame ->
                    async(start = CoroutineStart.UNDISPATCHED) { sendOne(item.members.first(), frame) }
                }
            }.map { pending -> pending?.map { it.await() } }
        }
        var completed = 0
        prepared.forEachIndexed { index, item ->
            if (item is Prepared.Frames) item.envelope?.let { sendToNewDevices(it, item.frames, requireNotNull(replies[index])) }
            val outcome = when (item) {
                is Prepared.Failed -> Outcome.Fail(item.code, item.permanent, retryAfterMillis = null)
                is Prepared.Frames -> combine(requireNotNull(replies[index]))
            }
            item.members.forEach { if (finish(it, outcome)) completed++ }
        }
        return completed
    }

    /**
     * A contact linked a device since we last looked: what was just sent goes to that device as well. Queued before
     * the original row is settled, so a crash in between repeats the send instead of losing it.
     */
    private suspend fun sendToNewDevices(sent: OutboxPayload.Envelope, frames: List<ClientFrame>, outcomes: List<Outcome>) {
        if (sent.onlyDevice != 0) return
        val counts = frames.zip(outcomes).mapNotNull { (frame, outcome) ->
            val count = (outcome as? Outcome.Sent)?.recipientDevices?.takeIf { it > 0 } ?: return@mapNotNull null
            frame.send.recipient.toUlidOrNull()?.toString()?.takeIf { it in sent.recipients }?.let { it to count }
        }.toMap()
        counts.forEach { (user, count) ->
            withContext(dispatchers.io) { discoverDevices(user, count) }.forEach { device ->
                val content = if (EnvelopeBurst.isBurst(sent.content)) {
                    sent.content
                } else {
                    EnvelopeBurst.encode(listOf(EnvelopeBurst.Item(sent.envelopeId, sent.content)))
                }
                enqueue(newResend(user, device.deviceId, content, sent.groupId, sent.flags))
            }
        }
    }

    private fun decode(entry: OutboxEntity): OutboxPayload? = try {
        OutboxPayload.decode(entry.payload.toByteArray())
    } catch (e: IOException) {
        SafeLogger.w(TAG, e) { "corrupt outbox payload ${entry.id}" }
        null
    }

    /** Groups consecutive, compatible message rows (same priority, recipients, group, flags; not scheduled) into bursts. */
    private fun units(batch: List<OutboxEntity>): List<SealUnit> {
        val out = mutableListOf<SealUnit>()
        val run = mutableListOf<Pair<OutboxEntity, OutboxPayload.Envelope>>()
        fun flush() {
            when (run.size) {
                0 -> Unit
                1 -> out += SealUnit(listOf(run[0].first), run[0].second)
                else -> out += burst(run.toList())
            }
            run.clear()
        }
        for (entry in batch) {
            val payload = decode(entry)
            val envelope = payload as? OutboxPayload.Envelope
            if (!config.bursts || entry.kind != OutboxKind.MESSAGE || envelope == null || envelope.deliverAtMillis != 0L) {
                flush()
                out += SealUnit(listOf(entry), payload)
                continue
            }
            val head = run.firstOrNull()
            val fits = head != null && compatible(head, entry to envelope) && run.size < EnvelopeBurst.MAX_ITEMS &&
                EnvelopeBurst.encodedSize(run.map { it.second.content } + envelope.content) <= EnvelopeBurst.MAX_BYTES
            if (head != null && !fits) flush()
            run += entry to envelope
        }
        flush()
        return out
    }

    private fun compatible(a: Pair<OutboxEntity, OutboxPayload.Envelope>, b: Pair<OutboxEntity, OutboxPayload.Envelope>): Boolean =
        a.first.priority == b.first.priority &&
            a.second.recipients.toSet() == b.second.recipients.toSet() &&
            a.second.groupId == b.second.groupId &&
            a.second.flags == b.second.flags &&
            a.second.selfSync == b.second.selfSync &&
            a.second.senderKeyDistribution == b.second.senderKeyDistribution &&
            a.second.expiresAtMillis == b.second.expiresAtMillis

    private fun burst(run: List<Pair<OutboxEntity, OutboxPayload.Envelope>>): SealUnit {
        val head = run.first().second
        val payload = OutboxPayload.Envelope(
            envelopeId = EnvelopeBurst.burstId(run.map { it.second.envelopeId }),
            recipients = head.recipients,
            content = EnvelopeBurst.encode(run.map { EnvelopeBurst.Item(it.second.envelopeId, it.second.content) }),
            groupId = head.groupId,
            flags = head.flags,
            selfSync = head.selfSync,
            senderKeyDistribution = head.senderKeyDistribution,
            expiresAtMillis = head.expiresAtMillis,
        )
        return SealUnit(run.map { it.first }, payload)
    }

    private suspend fun prepare(unit: SealUnit): Prepared = when (val payload = unit.payload) {
        null -> Prepared.Failed(unit.members, OutboxErrors.CORRUPT, permanent = true)
        is OutboxPayload.Receipt -> Prepared.Frames(unit.members, receiptFrames(payload))
        is OutboxPayload.Envelope -> when (val sealed = sealOrDefer(payload)) {
            is SealResult.Sealed -> Prepared.Frames(unit.members, sealed.envelopes.map { clientFrame { send = it } }, payload)
            is SealResult.MissingSessions -> {
                _sessionsNeeded.tryEmit(sealed.devices)
                Prepared.Failed(unit.members, OutboxErrors.NO_SESSION, permanent = false)
            }
            SealResult.NoDevices -> Prepared.Failed(unit.members, OutboxErrors.NO_DEVICES, permanent = true)
            is SealResult.Deferred -> Prepared.Failed(unit.members, sealed.code, permanent = false)
        }
    }

    /**
     * A crypto failure while sealing one unit settles that unit only: it must never end the processor, which would
     * stop every other chat's sends with it.
     */
    private suspend fun sealOrDefer(payload: OutboxPayload.Envelope): SealResult = try {
        withContext(dispatchers.default) { sealer.seal(payload) }
    } catch (e: UntrustedIdentityException) {
        SafeLogger.w(TAG, e) { "held: a recipient's new identity key awaits approval" }
        SealResult.Deferred(OutboxErrors.UNTRUSTED_IDENTITY)
    } catch (e: CryptoException) {
        SafeLogger.w(TAG, e) { "sealing failed; will retry" }
        SealResult.Deferred(OutboxErrors.CRYPTO)
    }

    private fun receiptFrames(payload: OutboxPayload.Receipt): List<ClientFrame> =
        payload.messageIds.chunked(MAX_IDS_PER_ACK).map { chunk ->
            clientFrame {
                ack = ackBatch {
                    kind = AckBatch.Kind.forNumber(payload.kind) ?: AckBatch.Kind.KIND_UNSPECIFIED
                    messageIds = WireIds.packIds(chunk)
                    chatId = payload.chatId.toByteString()
                    senderUser = payload.senderUser.toByteString()
                    ts = clock.nowMillis()
                }
            }
        }

    private sealed interface Outcome {
        class Sent(val serverTimestampMillis: Long?, val recipientDevices: Int = 0) : Outcome

        class Fail(val code: String, val permanent: Boolean, val retryAfterMillis: Long?) : Outcome
    }

    private suspend fun sendOne(entry: OutboxEntity, frame: ClientFrame): Outcome = try {
        val baseline = retryReplyWindow(config.sendTimeoutMillis, entry.lastErrorCode, entry.attempts)
        val budget = initialReplyWindow(
            replyBudget(frame.serializedSize, baseline),
            frame.hasSend() && dedicatedRelay(),
        )
        val progress = if (frame.hasSend()) watchReplies() else null
        val reply = awaitDurableReply(budget, { progress?.invoke() == true && scarce() }) {
            transport.send(entry.priority, frame)
        }
        when (reply) {
            null -> Outcome.Fail(OutboxErrors.TIMEOUT, permanent = false, retryAfterMillis = null)
            else -> {
                if (frame.hasAck() && !reply.hasError()) recentReads.record(frame.ack)
                deviceGone(frame, reply) ?: classify(reply)
            }
        }
    } catch (e: IOException) {
        SafeLogger.w(TAG, e) { "outbox send failed" }
        Outcome.Fail(OutboxErrors.IO, permanent = false, retryAfterMillis = null)
    }

    /** One device of an account that is no longer linked must not fail the message for the others. */
    private suspend fun deviceGone(frame: ClientFrame, reply: ServerFrame): Outcome? {
        val forget = onDeviceGone ?: return null
        if (!reply.hasError() || reply.error.code != ServerError.Code.UNKNOWN_RECIPIENT) return null
        if (!frame.hasSend() || frame.send.recipientDevice == DeviceAddress.ALL_DEVICES) return null
        val user = frame.send.recipient.toUlidOrNull()?.toString() ?: return null
        withContext(dispatchers.io) { forget(DeviceAddress(user, frame.send.recipientDevice)) }
        return Outcome.Fail(OutboxErrors.DEVICE_GONE, permanent = false, retryAfterMillis = 0L)
    }

    private fun classify(reply: ServerFrame): Outcome {
        if (!reply.hasError()) {
            return Outcome.Sent(reply.receipt.serverTs.takeIf { reply.hasReceipt() && it > 0 }, reply.receipt.recipientDevices)
        }
        val error = reply.error
        val permanent = when (error.code) {
            ServerError.Code.BAD_FRAME, ServerError.Code.UNKNOWN_RECIPIENT, ServerError.Code.PAYLOAD_TOO_LARGE -> true
            else -> false
        }
        // RATE_LIMITED (this device's send budget) and MAILBOX_FULL (the recipient's offline queue) both name the wait.
        val retryAfter = error.retryAfterMs.toLong().takeIf { error.code in SERVER_PACED && it > 0 }
        return Outcome.Fail(error.code.name, permanent, retryAfter)
    }

    /** Every envelope must be acknowledged for the row to complete; the worst failure decides otherwise. */
    private fun combine(outcomes: List<Outcome>): Outcome {
        val failures = outcomes.filterIsInstance<Outcome.Fail>()
        if (failures.isEmpty()) {
            return Outcome.Sent(outcomes.filterIsInstance<Outcome.Sent>().mapNotNull { it.serverTimestampMillis }.maxOrNull())
        }
        return failures.firstOrNull { it.permanent } ?: failures.maxBy { it.retryAfterMillis ?: 0L }
    }

    private suspend fun finish(entry: OutboxEntity, outcome: Outcome): Boolean = withContext(dispatchers.io) {
        val target = entry.targetMessageId.takeIf { entry.kind == OutboxKind.MESSAGE }
        when (outcome) {
            is Outcome.Sent -> transaction {
                outbox.acknowledge(listOf(entry.id))
                if (target != null) {
                    messages.advanceDeliveryStatus(target, MessageStatus.SENT)
                    outcome.serverTimestampMillis?.let { messages.setServerTimestamp(target, Instant.ofEpochMilli(it)) }
                }
                true
            }
            is Outcome.Fail -> if (outcome.permanent) {
                transaction {
                    outbox.markPermanentFailure(entry.id, outcome.code, now())
                    if (target != null) messages.setStatus(target, MessageStatus.FAILED)
                }
                SafeLogger.w(TAG) { "outbox ${entry.id} failed permanently: ${outcome.code}" }
                false
            } else {
                val delay = outcome.retryAfterMillis ?: retryDelay(entry.attempts)
                outbox.scheduleRetry(entry.id, Instant.ofEpochMilli(clock.nowMillis() + delay), outcome.code, now())
                false
            }
        }
    }

    /** Exponential backoff with full jitter on the upper half: 1 s, 2 s, 4 s ... capped at 5 min. */
    private fun retryDelay(attempts: Int): Long {
        val exponent = (attempts - 1).coerceIn(0, MAX_EXPONENT)
        val ceiling = (config.baseRetryMillis shl exponent).coerceAtMost(config.maxRetryMillis)
        return ceiling / 2 + random.nextLong(ceiling / 2 + 1)
    }

    private companion object {
        val RECEIPT_KINDS = listOf(OutboxKind.DELIVERY_RECEIPT, OutboxKind.READ_RECEIPT)
        val SERVER_PACED = setOf(ServerError.Code.RATE_LIMITED, ServerError.Code.MAILBOX_FULL)
        const val TAG = "Outbox"
        const val MAX_IDS_PER_ACK = 1_000
        const val MAX_EXPONENT = 20
        const val MIN_WAIT_MS = 10L
        const val CONTACT_ACK_IDS = 16
        const val CONTACT_ACK_ROWS = 8
        // TCP can repair individual segments. Amortize the sealed envelope and
        // reply for ready backlog only. Never wait for more items to arrive.
        const val STREAM_ITEMS = 32
        const val STREAM_CONTENT_BYTES = 2_048
        const val CONTACT_ITEMS = 4
        const val CONTACT_CONTENT_BYTES = 512
        const val FAILED_PASS_PAUSE_MS = 5_000L
    }
}

/**
 * A timeout is evidence that the previous wait was insufficient even after path samples expire.
 * Give only the affected row more time on its next attempt. This multiplier is applied only at claim time.
 */
internal fun retryReplyWindow(normal: Long, lastError: String?, attempts: Int): Long {
    if (lastError != OutboxErrors.TIMEOUT || attempts < 2 || normal !in 1 until MAX_RETRY_REPLY_MS) return normal
    return (normal * attempts.coerceAtMost(MAX_REPLY_FACTOR)).coerceAtMost(MAX_RETRY_REPLY_MS)
}

// A healthy setup sample can outlive a path change. A timed-out waiter cannot
// retract bytes already queued on an ordered stream. Reserve the existing
// durable reply ceiling for dedicated sends. Session loss still fails immediately.
internal fun initialReplyWindow(budget: Long, dedicatedSend: Boolean): Long =
    if (dedicatedSend && budget in 1L until MAX_RETRY_REPLY_MS) MAX_RETRY_REPLY_MS else budget

/** Keep the original send alive for one extra window only after genuine same-session progress. */
internal suspend fun awaitDurableReply(
    budget: Long,
    progressed: () -> Boolean,
    send: suspend () -> ServerFrame,
): ServerFrame? {
    if (budget !in 1 until MAX_RETRY_REPLY_MS) return withTimeoutOrNull(budget) { send() }
    val total = minOf(MAX_RETRY_REPLY_MS, budget * 2)
    return withTimeoutOrNull(total) {
        val pending = async { send() }
        try {
            val first = withTimeoutOrNull(budget) { pending.await() }
            first ?: if (progressed()) pending.await() else null
        } finally {
            pending.cancel()
        }
    }
}

private const val MAX_RETRY_REPLY_MS = 270_000L
private const val MAX_REPLY_FACTOR = 3
