package com.aether.core.network.scheduler

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.network.nqe.MessagingPolicy
import com.aether.core.network.nqe.NetworkPolicy
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.ReceiptMode
import com.aether.core.network.nqe.TypingIndicatorMode
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ackBatch
import com.aether.core.proto.wire.clientFrame
import com.google.protobuf.ByteString
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The four §4 traffic lanes, highest priority first. */
enum class Lane {
    /** Call signalling: sent the instant it is produced, never coalesced or queued behind anything. */
    P0_CALL_SIGNALING,

    /** Text messages, reactions, edits: coalesced into one radio burst on SURVIVAL_2G. */
    P1_TEXT_MESSAGES,

    /** Receipts and presence: merged and flushed every 3–5 s on 2G/3G. */
    P2_RECEIPTS_AND_PRESENCE,

    /** Media, stories, backup: yields completely during calls and 2G bursts. */
    P3_MEDIA_AND_BACKUP,
}

data class SchedulerConfig(
    /** Most P1 frames written in one coalesced burst. */
    val maxBurstFrames: Int = 64,
    /** On SURVIVAL_2G, P3 stays paused until higher lanes have been quiet this long. */
    val burstQuietMillis: Long = 2_000L,
)

/**
 * Phase 067 — the 4-lane priority scheduler in front of the relay connection.
 *
 * - **P0** ([signal]) bypasses every queue.
 * - **P1** ([send]) frames are written in submission order; on SURVIVAL_2G the first frame opens a
 *   `coalesceWindowMillis` window (250 ms) and everything submitted inside it leaves in one back-to-back burst so the
 *   radio wakes once.
 * - **P2** ([receipt], [presence]) receipts are merged into one `AckBatch` per (kind, chat, sender) and flushed per
 *   [ReceiptMode]; presence keeps only the newest state per chat, typing is suppressed or throttled per policy.
 * - **P3** ([sendBulk], [awaitBulkClearance]) waits while a call is active, and on SURVIVAL_2G while a burst of
 *   higher-priority traffic is in flight.
 */
class PriorityFrameScheduler(
    private val sink: RelayFrameSink,
    private val profile: StateFlow<NetworkProfile>,
    private val callActive: StateFlow<Boolean>,
    private val clock: Clock,
    private val config: SchedulerConfig = SchedulerConfig(),
    private val scarce: () -> Boolean = { false },
) {
    private class Outgoing(val frame: ClientFrame, val reply: CompletableDeferred<ServerFrame>)

    private data class ReceiptKey(val kind: AckBatch.Kind, val chat: ByteString, val sender: ByteString)

    private val textLane = Channel<Outgoing>(config.maxBurstFrames)
    private val p2Wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private val receipts = LinkedHashMap<ReceiptKey, LinkedHashSet<ByteString>>()
    private val presenceByChat = LinkedHashMap<ByteString, PresenceUpdate>()
    private val lastTypingSent = HashMap<ByteString, Long>()
    private var firstQueuedNanos: Long? = null
    private var forceFlush = false
    private var lastBurstNanos: Long? = null
    private val pendingText = MutableStateFlow(0)
    private val burstActive = MutableStateFlow(false)
    private val _bulkAllowed = MutableStateFlow(true)
    private var scope: CoroutineScope? = null

    /** False while P3 traffic must yield. */
    val bulkAllowed: StateFlow<Boolean> = _bulkAllowed.asStateFlow()

    private val messaging: MessagingPolicy get() = NetworkPolicy.of(profile.value).messaging

    fun start(scope: CoroutineScope): Job {
        this.scope = scope
        return scope.launch {
            launch { textLoop() }
            launch { receiptLoop() }
            launch { profile.collect { p2Wake.trySend(Unit) } }
            launch { burstDecay() }
            launch {
                combine(callActive, profile, burstActive, pendingText) { call, current, burst, queued ->
                    !call && !(current == NetworkProfile.SURVIVAL_2G && (burst || queued > 0))
                }.collect { _bulkAllowed.value = it }
            }
        }
    }

    /** P0: writes [frame] immediately and returns the relay's acknowledgement. */
    suspend fun signal(frame: ClientFrame): ServerFrame {
        markBurst()
        return sink.request(frame)
    }

    /** P1: queues [frame] behind earlier P1 frames and returns its acknowledgement (receipt or error). */
    suspend fun send(frame: ClientFrame): ServerFrame {
        val item = Outgoing(frame, CompletableDeferred())
        pendingText.update { it + 1 }
        item.reply.invokeOnCompletion { pendingText.update { it - 1 } }
        try {
            textLane.send(item)
            return item.reply.await()
        } finally {
            item.reply.cancel()
        }
    }

    /** A durable receipt already has a bounded outbox owner. It must not wait behind an unacknowledged text. */
    suspend fun sendReceipt(frame: ClientFrame): ServerFrame =
        if (scarce() && frame.hasAck()) sink.request(frame) else send(frame)

    /** P2: records receipts for [messageIds] (16-byte ULIDs); duplicates within a batch collapse. */
    fun receipt(kind: AckBatch.Kind, chatId: ByteString, senderUser: ByteString, messageIds: Collection<ByteString>) {
        if (messageIds.isEmpty()) return
        synchronized(lock) {
            val key = ReceiptKey(kind, chatId, senderUser)
            val ids = receipts.getOrPut(key) { LinkedHashSet() }
            ids.addAll(messageIds)
            if (ids.size >= MAX_IDS_PER_BATCH) forceFlush = true
            if (firstQueuedNanos == null) firstQueuedNanos = clock.monotonicNanos()
        }
        p2Wake.trySend(Unit)
    }

    /**
     * P2: offers a presence update. Returns false when policy drops it (typing suppressed/throttled, online state
     * not exchanged on this profile). Only the newest queued state per chat is sent.
     */
    fun presence(update: PresenceUpdate): Boolean {
        if (scarce()) return false
        val policy = messaging
        val admitted = when (update.state) {
            in TYPING_STATES -> admitTyping(update.chatId, policy.typing)
            PresenceUpdate.State.PAUSED -> policy.typing != TypingIndicatorMode.Suppressed
            else -> policy.realTimePresence
        }
        if (!admitted) return false
        synchronized(lock) {
            presenceByChat[update.chatId] = update
            if (firstQueuedNanos == null) firstQueuedNanos = clock.monotonicNanos()
        }
        p2Wake.trySend(Unit)
        return true
    }

    /** Sends every queued receipt and presence update now (e.g. before the process is backgrounded). */
    fun flushNow() {
        synchronized(lock) { forceFlush = true }
        p2Wake.trySend(Unit)
    }

    /** P3: suspends until bulk traffic may proceed. Media uploaders call this between chunks. */
    suspend fun awaitBulkClearance() {
        bulkAllowed.first { it }
    }

    /** P3: sends [frame] once bulk traffic is allowed. */
    suspend fun sendBulk(frame: ClientFrame): ServerFrame {
        awaitBulkClearance()
        return sink.request(frame)
    }

    private fun admitTyping(chat: ByteString, mode: TypingIndicatorMode): Boolean = when (mode) {
        TypingIndicatorMode.Suppressed -> false
        TypingIndicatorMode.RealTime -> true
        is TypingIndicatorMode.Throttled -> synchronized(lock) {
            val now = clock.monotonicNanos()
            val last = lastTypingSent[chat]
            if (last != null && now - last < mode.intervalMillis * NANOS_PER_MILLI) {
                false
            } else {
                lastTypingSent[chat] = now
                true
            }
        }
    }

    private suspend fun textLoop() {
        while (true) {
            val first = textLane.receive()
            val burst = mutableListOf(first)
            val window = if (scarce()) 0L else messaging.coalesceWindowMillis
            if (window > 0) {
                withTimeoutOrNull(window) {
                    while (burst.size < config.maxBurstFrames) burst += textLane.receive()
                }
            }
            while (burst.size < config.maxBurstFrames) burst += textLane.tryReceive().getOrNull() ?: break
            writeBurst(burst)
        }
    }

    private suspend fun writeBurst(burst: List<Outgoing>) {
        markBurst()
        for (item in burst) {
            if (!item.reply.isActive) continue
            if (scarce()) {
                val job = requireNotNull(scope).launch {
                    try {
                        item.reply.complete(sink.dispatch(item.frame).await())
                    } catch (e: IOException) {
                        item.reply.completeExceptionally(e)
                    } finally {
                        markBurst()
                    }
                }
                val cancellation = item.reply.invokeOnCompletion { if (item.reply.isCancelled) job.cancel() }
                try {
                    job.join()
                } finally {
                    cancellation.dispose()
                }
                continue
            }
            val handle = try {
                sink.dispatch(item.frame)
            } catch (e: IOException) {
                item.reply.completeExceptionally(e)
                continue
            }
            requireNotNull(scope).launch {
                try {
                    item.reply.complete(handle.await())
                } catch (e: IOException) {
                    item.reply.completeExceptionally(e)
                } finally {
                    markBurst()
                }
            }
        }
    }

    private suspend fun receiptLoop() {
        while (true) {
            val wait = millisUntilFlush()
            when {
                wait == null -> p2Wake.receive()
                wait > 0 -> withTimeoutOrNull(wait) { p2Wake.receive() }
                else -> flushP2()
            }
        }
    }

    /** null = nothing to do until woken; 0 = flush now. */
    private fun millisUntilFlush(): Long? = synchronized(lock) {
        val since = firstQueuedNanos ?: return@synchronized null
        if (forceFlush) return@synchronized 0L
        when (val mode = messaging.receipts) {
            ReceiptMode.Immediate -> 0L
            ReceiptMode.Deferred -> null
            is ReceiptMode.Batched ->
                (mode.intervalMillis - (clock.monotonicNanos() - since) / NANOS_PER_MILLI).coerceAtLeast(0L)
        }
    }

    private suspend fun flushP2() {
        val batches: List<Pair<ReceiptKey, List<ByteString>>>
        val presence: List<PresenceUpdate>
        synchronized(lock) {
            batches = receipts.map { (key, ids) -> key to ids.toList() }
            presence = presenceByChat.values.toList()
            receipts.clear()
            presenceByChat.clear()
            firstQueuedNanos = null
            forceFlush = false
        }
        markBurst()
        val ts = clock.nowMillis()
        for ((key, ids) in batches) {
            for (chunk in ids.chunked(MAX_IDS_PER_BATCH)) {
                val frame = clientFrame {
                    ack = ackBatch {
                        kind = key.kind
                        messageIds = ByteString.copyFrom(chunk)
                        chatId = key.chat
                        senderUser = key.sender
                        this.ts = ts
                    }
                }
                // This acknowledges an already committed envelope. It has no peer-facing state,
                // is exempt from the relay send budget and is repeated on mailbox redelivery.
                if (key.kind == AckBatch.Kind.SERVER_DELIVERY && scarce()) {
                    sink.post(frame)
                    continue
                }
                val handle = sink.dispatch(frame)
                requireNotNull(scope).launch {
                    try {
                        val reply = handle.await()
                        // Receipts spend the device's relay send budget: a refused batch is queued again once the
                        // budget has refilled instead of being lost.
                        if (reply.hasError() && reply.error.code == ServerError.Code.RATE_LIMITED) {
                            delay((reply.error.retryAfterMs.toLong() and UINT_MASK).coerceAtLeast(MIN_RETRY_MILLIS))
                            receipt(key.kind, key.chat, key.sender, chunk)
                        }
                    } catch (e: IOException) {
                        SafeLogger.w(TAG, e) { "receipt batch not acknowledged" }
                    }
                }
            }
        }
        for (update in presence) {
            if (scarce()) break
            sink.post(clientFrame { this.presence = update })
        }
    }

    private fun markBurst() {
        synchronized(lock) {
            lastBurstNanos = clock.monotonicNanos()
            burstActive.value = true
        }
    }

    private suspend fun burstDecay() {
        while (true) {
            burstActive.first { it }
            val idle = synchronized(lock) {
                val last = lastBurstNanos ?: 0L
                val left = config.burstQuietMillis - (clock.monotonicNanos() - last) / NANOS_PER_MILLI
                if (left <= 0) burstActive.value = false
                left
            }
            if (idle > 0) delay(idle)
        }
    }

    private companion object {
        const val TAG = "FrameScheduler"
        const val NANOS_PER_MILLI = 1_000_000L

        /** The relay's per-`AckBatch` id limit. */
        const val MAX_IDS_PER_BATCH = 1_000
        const val UINT_MASK = 0xFFFF_FFFFL
        const val MIN_RETRY_MILLIS = 100L
        val TYPING_STATES = setOf(PresenceUpdate.State.TYPING, PresenceUpdate.State.RECORDING_VOICE)
    }
}
