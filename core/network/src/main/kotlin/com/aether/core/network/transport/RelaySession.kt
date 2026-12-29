package com.aether.core.network.transport

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Serializes client frames into codec frames and parses server frames (implemented by `WireFrameCodec`). */
interface RelayFrameCodec {
    fun encodeClient(frame: ClientFrame): ByteArray

    fun decodeServer(frame: ByteArray): ServerFrame

    /** Resets per-session compact alias tables when a fresh (non-resumed) relay session begins. */
    fun resetSession() = Unit
}

/** The connection dropped before the server acknowledged a request; it is safe to resend (sends are idempotent). */
class ConnectionLostException(cause: Throwable?) : TransportException("relay connection lost", cause)

/**
 * The logical streams multiplexed over one relay connection. Each is an independent, ordered queue so a slow
 * consumer of one (e.g. a 10 000-message catch-up) never delays call signalling or presence.
 */
class RelayStreams internal constructor() {
    /** `ServerFrame.deliver`: encrypted envelopes (live and mailbox drain). */
    val deliveries = Channel<ServerFrame>(DELIVERY_BUFFER)

    /** `ServerFrame.ack`: end-to-end delivery/read/played receipts relayed from peers. */
    val receipts = Channel<ServerFrame>(Channel.UNLIMITED)

    /** `ServerFrame.call`: WebRTC signalling (never queued behind anything else). */
    val calls = Channel<ServerFrame>(Channel.UNLIMITED)

    /** `ServerFrame.presence`: typing/online; only the freshest state matters. */
    val presence = Channel<ServerFrame>(PRESENCE_BUFFER, BufferOverflow.DROP_OLDEST)

    /** `ServerFrame.sync`: cursor replies to `SyncCursor` requests. */
    val sync = Channel<ServerFrame>(Channel.UNLIMITED)

    /** Group events, stories, prekey bundles and unsolicited errors. */
    val control = Channel<ServerFrame>(Channel.UNLIMITED)

    internal suspend fun route(frame: ServerFrame) {
        when (frame.bodyCase) {
            ServerFrame.BodyCase.DELIVER -> deliveries.send(frame)
            ServerFrame.BodyCase.ACK -> receipts.send(frame)
            ServerFrame.BodyCase.CALL -> calls.send(frame)
            ServerFrame.BodyCase.PRESENCE -> presence.send(frame)
            ServerFrame.BodyCase.SYNC -> sync.send(frame)
            else -> control.send(frame)
        }
    }

    /** Ends every stream normally: consumers drain what arrived, the session's [RelaySession.closed] carries the cause. */
    internal fun close() {
        listOf(deliveries, receipts, calls, presence, sync, control).forEach { it.close() }
    }

    private companion object {
        const val DELIVERY_BUFFER = 256
        const val PRESENCE_BUFFER = 64
    }
}

/**
 * Phase 063 — request/response multiplexing over one [FrameConnection].
 *
 * Every client frame gets a connection-scoped `seq`; the relay echoes it in `ServerFrame.ack_seq` on the first
 * reply, which completes the matching [request]. Frames that answer no request are routed to [streams]. Round-trip
 * times of acknowledged requests are reported to [onRoundTrip] as passive NQE samples.
 */
class RelaySession(
    val connection: FrameConnection,
    private val codec: RelayFrameCodec,
    private val clock: Clock,
    private val onRoundTrip: (Long) -> Unit = {},
    private val onActivity: () -> Unit = {},
) {
    private val seq = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val submitted = Channel<Unit>(Channel.CONFLATED)
    private val _closed = CompletableDeferred<Throwable?>()

    @Volatile
    private var closeCause: Throwable? = null

    private class Pending(val reply: CompletableDeferred<ServerFrame>, val sentAtNanos: Long, val frameBytes: Int)

    /** Attached before the reader starts. Count each successful sequence only once. */
    internal var onAcknowledged: (Int, Long, Int) -> Unit = { _, _, _ -> }

    val streams = RelayStreams()

    /**
     * The reconnect window the gateway announced with an unsolicited `SERVER_RESTARTING` before closing this session,
     * or null when it sent none. The client waits a random delay within it so a restart is not followed by every
     * device reconnecting in the same second.
     */
    @Volatile
    var restartSpreadMillis: Long? = null
        private set

    /** Completes with the failure cause (or null for an orderly close) when the read loop ends. */
    val closed: Deferred<Throwable?> get() = _closed

    val isOpen: Boolean get() = connection.isOpen && !_closed.isCompleted

    @Volatile
    private var reader: Job? = null

    @Volatile
    private var lastDecodedNanos: Long? = null

    @Volatile
    private var successfulReplies = 0L

    /** A matched non-error reply on this session only. Never treats unsolicited traffic as forward progress. */
    fun watchReplies(): () -> Boolean {
        val before = successfulReplies
        return { isOpen && successfulReplies != before }
    }

    /** One local timer for a burst. No idle polling or extra packets. */
    internal suspend fun watchPending(threshold: Long, onStall: () -> Unit) {
        require(threshold > 0)
        while (submitted.receiveCatching().isSuccess) {
            if (!isOpen) return
            if (pending.isEmpty()) continue
            delay(threshold)
            if (isOpen && awaitingReplyFor(threshold)) onStall()
        }
    }

    /** Sample before dispatching a keepalive so a probe cannot validate its own wait. */
    internal fun awaitingReplyFor(millis: Long): Boolean {
        val now = clock.monotonicNanos()
        return pending.values.any { (now - it.sentAtNanos) / NANOS_PER_MILLI >= millis }
    }

    internal fun recentlyReceived(windowMillis: Long): Boolean {
        val at = lastDecodedNanos ?: return false
        return (clock.monotonicNanos() - at) / NANOS_PER_MILLI in 0 until windowMillis
    }

    @Volatile
    internal var closeCategory: String = "remote"
        private set

    /** Starts the read loop in [scope]. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        var failure: Throwable? = null
        try {
            for (raw in connection.incoming) {
                onActivity()
                val frame = try {
                    codec.decodeServer(raw)
                } catch (e: java.io.IOException) {
                    SafeLogger.w(TAG) { "dropping undecodable server frame: ${e.javaClass.simpleName}" }
                    continue
                }
                lastDecodedNanos = clock.monotonicNanos()
                dispatch(frame, raw.size)
            }
        } catch (e: java.io.IOException) {
            failure = e
        } catch (_: ClosedSendChannelException) {
            // close() raced a frame being routed (or a consumer-starved stream): the session already ended in order.
        } finally {
            shutdown(failure)
        }
    }.also { reader = it }

    private suspend fun dispatch(frame: ServerFrame, receivedBytes: Int) {
        var answered = false
        for (ackSeq in frame.ackSeqList) {
            val waiter = pending.remove(ackSeq) ?: continue
            val elapsed = (clock.monotonicNanos() - waiter.sentAtNanos) / NANOS_PER_MILLI
            onRoundTrip(elapsed)
            if (!frame.hasError()) {
                successfulReplies++
                onAcknowledged(waiter.frameBytes, elapsed, if (answered) 0 else receivedBytes)
            }
            waiter.reply.complete(frame)
            answered = true
        }
        if (answered || frame.bodyCase == ServerFrame.BodyCase.BODY_NOT_SET) return
        if (frame.hasError()) {
            if (frame.error.code == ServerError.Code.SERVER_RESTARTING) {
                restartSpreadMillis = frame.error.retryAfterMs.toLong() and UINT_MASK
            } else {
                SafeLogger.w(TAG) { "unsolicited server error: ${frame.error.code}" }
            }
        }
        streams.route(frame)
    }

    /** Sends [frame] and suspends until the relay's acknowledging reply (which may be a `ServerError`). */
    suspend fun request(frame: ClientFrame): ServerFrame {
        val reply = dispatch(frame)
        return try {
            reply.await()
        } finally {
            reply.cancel()
        }
    }

    /**
     * Sends [frame] now and returns the pending acknowledging reply. The deferred fails with [ConnectionLostException]
     * if this connection ends first. Sends happen in call order.
     */
    suspend fun dispatch(frame: ClientFrame): Deferred<ServerFrame> {
        val number = nextSeq()
        val encoded = codec.encodeClient(frame.toBuilder().setSeq(number).build())
        val waiter = Pending(CompletableDeferred(), clock.monotonicNanos(), encoded.size)
        pending[number] = waiter
        submitted.trySend(Unit)
        waiter.reply.invokeOnCompletion { pending.remove(number) }
        try {
            if (_closed.isCompleted) throw ConnectionLostException(closeCause)
            connection.send(encoded)
        } catch (e: CancellationException) {
            waiter.reply.cancel(e)
            throw e
        } catch (e: java.io.IOException) {
            val lost = e as? ConnectionLostException ?: ConnectionLostException(e)
            waiter.reply.completeExceptionally(lost)
            throw lost
        }
        onActivity()
        // A shutdown that raced the send must not leave the waiter hanging.
        if (_closed.isCompleted) waiter.reply.completeExceptionally(ConnectionLostException(closeCause))
        return waiter.reply
    }

    /** Sends [frame] without waiting for its acknowledgement (presence, receipts batched by the scheduler). */
    suspend fun post(frame: ClientFrame) {
        if (_closed.isCompleted) throw ConnectionLostException(closeCause)
        connection.send(codec.encodeClient(frame.toBuilder().setSeq(0).build()))
        onActivity()
    }

    fun close(reason: String) {
        closeCategory = when (reason) {
            "heartbeat timeout" -> "heartbeat"
            "no answer after wake-up" -> "wake"
            "network lost", "default network changed", "migration failed" -> "network"
            "client stopped" -> "stopped"
            else -> "local"
        }
        connection.close(reason)
        shutdown(null)
        // Closing a stream does not wake a read loop suspended on a full one (its frame counts as already sent), so
        // a consumer that stopped draining would otherwise pin the loop, and the connection, forever.
        reader?.cancel()
    }

    private fun shutdown(cause: Throwable?) {
        if (_closed.isCompleted) return
        closeCause = cause
        if (!_closed.complete(cause)) return
        val lost = ConnectionLostException(cause)
        pending.values.forEach { it.reply.completeExceptionally(lost) }
        pending.clear()
        submitted.close()
        streams.close()
    }

    /** uint32 sequence numbers; 0 is reserved for "no acknowledgement wanted". */
    private fun nextSeq(): Int {
        while (true) {
            val n = seq.incrementAndGet()
            if (n != 0) return n
        }
    }

    private companion object {
        const val TAG = "RelaySession"
        const val NANOS_PER_MILLI = 1_000_000L
        const val UINT_MASK = 0xFFFF_FFFFL
    }
}
