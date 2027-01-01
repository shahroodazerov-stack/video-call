package com.aether.core.network.relay

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.network.heartbeat.DozeState
import com.aether.core.network.heartbeat.HeartbeatController
import com.aether.core.network.heartbeat.HeartbeatEnvironment
import com.aether.core.network.heartbeat.HeartbeatPolicy
import com.aether.core.network.heartbeat.NatTimeoutProber
import com.aether.core.network.nqe.ConnectivityMonitor
import com.aether.core.network.nqe.LinkEvent
import com.aether.core.network.nqe.LinkSnapshot
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.retry.CircuitBreaker
import com.aether.core.network.retry.DecorrelatedJitterBackoff
import com.aether.core.network.scheduler.RelayFrameSink
import com.aether.core.network.scheduler.ReplyHandle
import com.aether.core.network.transport.AetherTransportSocket
import com.aether.core.network.transport.ConnectionLostException
import com.aether.core.network.transport.FrameConnection
import com.aether.core.network.transport.RelayFrameCodec
import com.aether.core.network.transport.RelaySession
import com.aether.core.network.transport.TransportException
import com.aether.core.network.transport.TransportKind
import com.aether.core.network.transport.TransportUnauthorizedException
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.Ping
import com.aether.core.proto.wire.PresenceUpdate
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/** Lifecycle of the relay connection, for the network status pill and diagnostics. */
sealed interface ConnectionState {
    /** No validated network. */
    data object Offline : ConnectionState

    data class Connecting(val attempt: Int) : ConnectionState

    data class Connected(val transport: TransportKind) : ConnectionState

    data class WaitingToRetry(val delayMillis: Long, val attempt: Int) : ConnectionState

    /** The circuit breaker is open (server overloaded / rate limited). */
    data class CircuitOpen(val remainingMillis: Long) : ConnectionState

    data object Stopped : ConnectionState
}

/**
 * The relay connection supervisor (Phases 063/065/066/071): keeps exactly one authenticated [RelaySession] alive
 * whenever a validated network exists, with decorrelated-jitter backoff (500 ms .. 60 s, reset instantly on
 * `onAvailable`), a half-open circuit breaker, adaptive heartbeats, and handover handling.
 *
 * Callers use [request]: it waits for a connected session and transparently resends a frame whose connection broke
 * before the server acknowledged it (relay sends are idempotent by message ULID), so no frame is lost across
 * reconnects and no acknowledged frame is ever sent twice. Server pushes are exposed as per-kind streams that
 * survive reconnects.
 */
class RelayClient(
    private val socket: AetherTransportSocket,
    private val codec: RelayFrameCodec,
    private val tokens: AuthTokenProvider,
    private val connectivity: ConnectivityMonitor,
    private val estimator: NetworkQualityEstimator,
    private val doze: DozeState,
    private val clock: Clock,
    private val random: Random = Random.Default,
    private val prober: NatTimeoutProber = NatTimeoutProber(),
    private val breaker: CircuitBreaker = CircuitBreaker(clock),
    /** True while the user can see the app; shortens the wait after a gateway restart notice. */
    private val foreground: StateFlow<Boolean> = MutableStateFlow(false),
) : RelayFrameSink {
    private val backoff = DecorrelatedJitterBackoff(random = random)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Set by [revive]: the next backoff pause is skipped, even if it had not begun when [revive] was called. */
    private val hurry = AtomicBoolean(false)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Offline)
    private val _session = MutableStateFlow<RelaySession?>(null)

    /** Fixed categories only, never the close message or exception text. */
    @Volatile
    var previousCloseCategory: String = "none"
        private set

    @Volatile
    private var currentLink: LinkSnapshot = LinkSnapshot.NONE

    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    /** The live session, if connected. */
    val session: StateFlow<RelaySession?> = _session.asStateFlow()

    private val _deliveries = Channel<ServerFrame>(DELIVERY_BUFFER)
    private val _receipts = Channel<ServerFrame>(Channel.UNLIMITED)
    private val _sync = Channel<ServerFrame>(Channel.UNLIMITED)
    private val _calls = MutableSharedFlow<ServerFrame>(extraBufferCapacity = SIGNAL_BUFFER)
    private val _presence =
        MutableSharedFlow<ServerFrame>(extraBufferCapacity = SIGNAL_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _control = MutableSharedFlow<ServerFrame>(extraBufferCapacity = SIGNAL_BUFFER)

    /** Encrypted envelopes; single consumer (the inbound pipeline). Backpressure throttles the socket reader. */
    val deliveries: ReceiveChannel<ServerFrame> get() = _deliveries

    /** End-to-end receipts relayed from peers; single consumer. */
    val receipts: ReceiveChannel<ServerFrame> get() = _receipts

    /** `SyncCursor` replies; single consumer (the delta sync engine). */
    val syncReplies: ReceiveChannel<ServerFrame> get() = _sync

    val calls: SharedFlow<ServerFrame> = _calls.asSharedFlow()
    val presence: SharedFlow<ServerFrame> = _presence.asSharedFlow()
    val control: SharedFlow<ServerFrame> = _control.asSharedFlow()

    @Volatile
    private var runScope: CoroutineScope? = null

    fun start(scope: CoroutineScope): Job = scope.launch {
        runScope = this
        launch { watchLink() }
        try {
            connectLoop()
        } finally {
            _state.value = ConnectionState.Stopped
            _session.value?.close("client stopped")
        }
    }

    /**
     * Sends [frame] and returns the server's acknowledging reply. Suspends while offline; resends after a connection
     * loss. Wrap in a timeout to bound the wait.
     */
    override suspend fun request(frame: ClientFrame): ServerFrame {
        while (true) {
            val live = _session.filterNotNull().first { it.isOpen }
            try {
                val reply = live.request(frame)
                if (reply.hasError() && reply.error.code == ServerError.Code.RATE_LIMITED) {
                    breaker.trip(reply.error.retryAfterMs.toLong())
                }
                estimator.recordOutcome(lost = false)
                return reply
            } catch (e: ConnectionLostException) {
                estimator.recordOutcome(lost = true)
                SafeLogger.w(TAG, e) { "frame unacknowledged on a dropped connection; resending on the next one" }
            }
        }
    }

    /**
     * Writes [frame] on the live session now (waiting for one if offline) and returns its acknowledgement handle. If
     * the connection drops before the reply, awaiting the handle resends the frame on the next connection.
     */
    override suspend fun dispatch(frame: ClientFrame): ReplyHandle {
        while (true) {
            val live = _session.filterNotNull().first { it.isOpen }
            val pending = try {
                live.dispatch(frame)
            } catch (e: ConnectionLostException) {
                SafeLogger.w(TAG, e) { "dispatch hit a dropping connection; retrying on the next one" }
                continue
            }
            return ReplyHandle {
                try {
                    val reply = pending.await()
                    if (reply.hasError() && reply.error.code == ServerError.Code.RATE_LIMITED) {
                        breaker.trip(reply.error.retryAfterMs.toLong())
                    }
                    estimator.recordOutcome(lost = false)
                    reply
                } catch (e: ConnectionLostException) {
                    estimator.recordOutcome(lost = true)
                    SafeLogger.w(TAG, e) { "dispatched frame unacknowledged; resending on the next connection" }
                    request(frame)
                } finally {
                    pending.cancel()
                }
            }
        }
    }

    /** Retain withdrawals and mailbox cleanup across reconnects. Activity hints can expire. */
    override suspend fun post(frame: ClientFrame) {
        if (frame.hasPresence() && frame.presence.state in TRANSIENT_HINTS) {
            postHint(frame)
            return
        }
        while (true) {
            val live = _session.filterNotNull().first { it.isOpen }
            try {
                live.post(frame)
                return
            } catch (e: TransportException) {
                SafeLogger.w(TAG, e) { "post failed; retrying on the next connection" }
            }
        }
    }

    private suspend fun postHint(frame: ClientFrame) {
        val live = withTimeoutOrNull(HINT_WINDOW_MS) { _session.filterNotNull().first { it.isOpen } } ?: return
        if (estimator.scarce() || live.awaitingReplyFor(PENDING_STALL_MS)) return
        try {
            live.post(frame)
        } catch (_: TransportException) {
            SafeLogger.d(TAG) { "activity hint expired during handover" }
        }
    }

    /** Forces the current connection down and reconnects (e.g. after the app learned its token was revoked). */
    fun reconnect(reason: String) {
        _session.value?.close(reason)
        wake.trySend(Unit)
    }

    /**
     * For a phone that was woken up (a push, a background job): its connection may have died unnoticed while it slept.
     * A sleeping phone uses the background probe limit. A foreground worker defers to recent path progress and
     * gives a probe the same budget as its heartbeat. Without a session the next attempt
     * starts now instead of after the backoff. Returns once that is decided, not once connected ([session]).
     */
    suspend fun revive() {
        val live = _session.value
        if (live != null && live.isOpen) {
            // A worker can wake concurrently with an active foreground conversation. Only a
            // successfully decoded inbound frame is evidence that the remote path was alive.
            val active = foreground.value
            val window = if (live.awaitingReplyFor(0L)) HeartbeatPolicy.SURVIVAL_OR_DOZE_MILLIS else FOREGROUND_ACTIVITY_MS
            if (active && live.recentlyReceived(window)) return
            // A foreground worker can wake on the first send, before the first
            // slow RTT is observable. Keep its single probe behind the ordered
            // data for the same bounded window as a stalled heartbeat.
            val budget = when {
                active && live.connection.negotiatedProtocol == "aether-relay-rs/2" ->
                    2 * HeartbeatPolicy.SURVIVAL_OR_DOZE_MILLIS
                active -> HeartbeatPolicy.SURVIVAL_OR_DOZE_MILLIS
                estimator.scarce(currentLink.networkId) -> MIN_SCARCE_PONG_MS
                else -> PROBE_MS
            }
            if (answers(live, budget)) return
            if (foreground.value && (live.recentlyReceived(budget) || live.connection.receivingRecord(budget))) return
            SafeLogger.i(TAG) { "connection did not survive sleep; re-attaching" }
        }
        // Before the close: the loop may reach its pause at once.
        hurry.set(true)
        live?.close("no answer after wake-up")
        wake.trySend(Unit)
    }

    /** Only periodic polling can yield. Push, reattachment and manual sync still run immediately. */
    fun deferPeriodicFetch(): Boolean {
        val live = session.value ?: return false
        if (!foreground.value || !live.isOpen) return false
        return live.awaitingReplyFor(PENDING_STALL_MS) ||
            (estimator.scarce() && live.recentlyReceived(FOREGROUND_ACTIVITY_MS))
    }

    private suspend fun answers(live: RelaySession, timeoutMillis: Long): Boolean {
        val ping = ClientFrame.newBuilder().setPing(Ping.newBuilder().setClientTs(clock.nowMillis())).build()
        return withTimeoutOrNull(timeoutMillis) {
            try {
                live.request(ping).hasPong()
            } catch (e: IOException) {
                SafeLogger.d(TAG) { "ping failed (${e.javaClass.simpleName})" }
                false
            }
        } == true
    }

    private suspend fun watchLink() {
        connectivity.events.collect { event ->
            when (event) {
                is LinkEvent.Available -> {
                    // Phase 066: a (new) network is up — retry immediately instead of sleeping out the backoff.
                    backoff.reset()
                    wake.trySend(Unit)
                    onDefaultNetworkChanged(event.networkId)
                }
                is LinkEvent.Lost -> onNetworkLost(event.networkId)
                is LinkEvent.CapabilitiesChanged -> when {
                    event.networkId != currentLink.networkId -> onDefaultNetworkChanged(event.networkId)
                    event.snapshot.blocked -> onNetworkLost(event.networkId)
                    else -> Unit
                }
            }
        }
    }

    /**
     * Phase 071: a TCP WebSocket cannot survive its network disappearing, so it is closed at once (its unacknowledged
     * frames are resent on the next connection). A QUIC stream is left alone: Cronet migrates it to the new default
     * network, and the heartbeat declares it dead if migration fails.
     */
    private fun onNetworkLost(networkId: Long) {
        val live = _session.value ?: return
        if (networkId != currentLink.networkId) return
        if (live.connection.kind != TransportKind.HTTP3_STREAM) {
            SafeLogger.i(TAG) { "network lost under ${live.connection.kind}; re-attaching" }
            live.close("network lost")
        }
    }

    /**
     * Phase 071: the default network moved (e.g. Wi-Fi joined while on cellular) without the old one being lost.
     * A WebSocket stays pinned to the old network's socket, so it is re-attached on the new default network; its
     * unacknowledged frames are resent there (the relay deduplicates by message id). A QUIC stream migrates; one
     * immediate ping verifies the migration and re-attaches if it failed.
     */
    private fun onDefaultNetworkChanged(networkId: Long) {
        val live = _session.value ?: return
        if (networkId == currentLink.networkId || !live.isOpen) return
        if (live.connection.kind != TransportKind.HTTP3_STREAM) {
            SafeLogger.i(TAG) { "default network changed under ${live.connection.kind}; re-attaching" }
            live.close("default network changed")
            return
        }
        val scope = runScope ?: return
        scope.launch {
            if (!answers(live, MIGRATION_PROBE_MS) && live.isOpen) {
                SafeLogger.i(TAG) { "QUIC migration not confirmed; re-attaching" }
                live.close("migration failed")
            }
        }
    }

    private suspend fun connectLoop() = coroutineScope {
        var forceRefresh = false
        while (isActive) {
            if (!connectivity.link.value.usable) _state.value = ConnectionState.Offline
            val link = connectivity.link.first { it.usable }
            val openFor = breaker.remainingOpenMillis()
            if (openFor > 0 || !breaker.tryAcquire()) {
                _state.value = ConnectionState.CircuitOpen(openFor)
                sleepOrWake(openFor.coerceAtLeast(MIN_BREAKER_POLL_MS), resettable = false)
                continue
            }
            _state.value = ConnectionState.Connecting(backoff.attempts + 1)
            var started: Long? = null
            val connection = try {
                val token = tokens.token(forceRefresh)
                val begin = clock.monotonicNanos()
                started = begin
                connectOn(link, token)?.also {
                    val elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(clock.monotonicNanos() - begin)
                    estimator.recordRelaySetup(link.networkId, elapsed)
                }
            } catch (e: TransportUnauthorizedException) {
                forceRefresh = true
                failed(e)
                continue
            } catch (e: IOException) {
                if (started != null && clock.monotonicNanos() - started >= STALLED_SETUP_NANOS) estimator.recordStall(link.networkId)
                failed(e)
                continue
            }
            if (connection != null) {
                forceRefresh = false
                breaker.onSuccess()
                runSession(connection, link)
            } else {
                breaker.release()
            }
        }
    }

    /**
     * One connection attempt over [link], or null if the default network moved while it was being set up. Setting up
     * may take minutes on purpose, for very slow links, but an attempt bound to the network that was left only waits
     * out its time limit, and everything queued for the server waits with it.
     */
    private suspend fun connectOn(link: LinkSnapshot, token: String): FrameConnection? = supervisorScope {
        val attempt = async {
            estimator.duringSetup(link.networkId) {
                socket.connect(token, link.networkId, estimator.scarce(link.networkId))
            }
        }
        var moved = false
        val watch = launch {
            connectivity.link.first { it.usable && it.networkId != link.networkId }
            moved = true
            attempt.cancel()
        }
        try {
            attempt.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!moved) throw e
            SafeLogger.i(TAG) { "default network changed while connecting; starting over" }
            null
        } finally {
            watch.cancel()
        }
    }

    private suspend fun failed(error: Throwable) {
        // A failure while offline says nothing about the gateway: hand a half-open trial back instead of counting it.
        if (connectivity.link.value.usable) breaker.onFailure() else breaker.release()
        val delayMillis = backoff.next()
        SafeLogger.i(TAG) { "connect failed (${error.javaClass.simpleName}); retry in ${delayMillis}ms" }
        _state.value = ConnectionState.WaitingToRetry(delayMillis, backoff.attempts)
        sleepOrWake(delayMillis, resettable = true)
    }

    /**
     * The gateway announced a restart: reconnect after a uniformly random delay within its [spreadMillis] window
     * (capped at [MAX_RESTART_SPREAD_MS]), so the whole fleet does not handshake with the new process at once. A
     * network change does not cut the wait short; that is exactly when every phone would otherwise line up again.
     */
    private suspend fun awaitRestart(spreadMillis: Long) {
        backoff.reset()
        val window = spreadMillis.coerceIn(0, MAX_RESTART_SPREAD_MS)
        val delayMillis = random.nextLong(window + 1)
        SafeLogger.i(TAG) { "gateway restarting; reconnect in ${delayMillis}ms" }
        _state.value = ConnectionState.WaitingToRetry(delayMillis, backoff.attempts)
        // A phone in use (or opened during the wait) draws again from a short window: few phones are in the
        // foreground at once, and their user is watching the connection indicator.
        val opened = withTimeoutOrNull(delayMillis) { foreground.first { it } } != null
        if (opened) {
            val short = random.nextLong(minOf(window, FOREGROUND_RESTART_SPREAD_MS) + 1)
            _state.value = ConnectionState.WaitingToRetry(short, backoff.attempts)
            delay(short)
        }
    }

    /** Sleeps [millis]; a backoff sleep ([resettable]) ends early when the network comes back. */
    private suspend fun sleepOrWake(millis: Long, resettable: Boolean) {
        while (wake.tryReceive().isSuccess) Unit // drop stale wake-ups
        if (resettable && hurry.getAndSet(false)) return
        if (!resettable) return delay(millis)
        withTimeoutOrNull(millis) { wake.receive() }
        hurry.set(false)
    }

    private suspend fun runSession(connection: FrameConnection, link: LinkSnapshot) = coroutineScope {
        currentLink = link
        hurry.set(false)
        if (!connection.resumed) codec.resetSession()
        lateinit var heartbeat: HeartbeatController
        val progressed = AtomicBoolean(false)
        val session = RelaySession(
            connection,
            codec,
            clock,
            onRoundTrip = {
                progressed.set(true)
                estimator.recordRtt(it)
            },
            onActivity = { heartbeat.onActivity() },
        )
        heartbeat = HeartbeatController(
            env = object : HeartbeatEnvironment {
                override fun baseInterval(): Long {
                    val base = HeartbeatPolicy.baseInterval(estimator.profile.value, link.transport, doze.dozing.value)
                    if (session.awaitingReplyFor(PENDING_STALL_MS)) {
                        estimator.recordStall(link.networkId)
                        return HeartbeatPolicy.SURVIVAL_OR_DOZE_MILLIS
                    }
                    val rtt = estimator.metrics.value.rttMillis?.toLong() ?: 0L
                    return HeartbeatPolicy.relayInterval(base, estimator.scarce(link.networkId), rtt)
                }

                override fun pongBudget(interval: Long): Long = HeartbeatPolicy.streamBudget(
                    ordinaryBudget(interval),
                    connection.negotiatedProtocol,
                    estimator.scarce(link.networkId),
                    foreground.value,
                )

                private fun ordinaryBudget(interval: Long): Long = if (session.awaitingReplyFor(PENDING_STALL_MS)) {
                    // The ping will sit behind a real request on this ordered stream. An old
                    // healthy RTT sample cannot provide an upper bound for that queue.
                    estimator.recordStall(link.networkId)
                    MAX_SCARCE_PONG_MS
                } else if (estimator.scarce(link.networkId)) {
                    val rtt = estimator.metrics.value.rttMillis ?: 0.0
                    val floor = maxOf(MIN_SCARCE_PONG_MS, HeartbeatPolicy.idleProbeBudget(interval, foreground.value))
                    (interval + rtt.toLong()).coerceIn(floor, MAX_SCARCE_PONG_MS)
                } else {
                    HeartbeatPolicy.idleProbeBudget(interval, foreground.value)
                }

                override fun inboundProgress(window: Long) =
                    session.recentlyReceived(window) || (foreground.value && connection.receivingRecord(window))

                override fun extendedProgressBudget() = HeartbeatPolicy.extendOnProgress(
                    connection.negotiatedProtocol,
                    estimator.scarce(link.networkId),
                    foreground.value,
                )

                override fun allowFinalWindow() = estimator.scarce(link.networkId)

                override val networkId = link.networkId
                override suspend fun ping(): Boolean = session.request(
                    ClientFrame.newBuilder().setPing(Ping.newBuilder().setClientTs(clock.nowMillis())).build(),
                ).hasPong()
            },
            prober = prober,
            clock = clock,
            onDead = {
                estimator.recordStall(link.networkId)
                session.close("heartbeat timeout")
            },
        )
        session.onAcknowledged = { bytes, elapsed, received ->
            estimator.acknowledged(link.networkId, bytes, elapsed, received)
        }
        val stallWatch = launch {
            session.watchPending(PENDING_STALL_MS) { estimator.recordStall(link.networkId) }
        }
        val reader = session.start(this)
        val pumps = listOf(
            launch {
                for (f in session.streams.deliveries) {
                    progressed.set(true)
                    _deliveries.send(f)
                }
            },
            launch {
                for (f in session.streams.receipts) {
                    progressed.set(true)
                    _receipts.send(f)
                }
            },
            launch {
                for (f in session.streams.sync) {
                    progressed.set(true)
                    _sync.send(f)
                }
            },
            launch {
                for (f in session.streams.calls) {
                    // The gateway hands over stored signals as soon as it is reached. An app that a call just started
                    // may not listen yet, and a flow without a collector drops what it is given.
                    _calls.subscriptionCount.first { it > 0 }
                    _calls.emit(f)
                }
            },
            launch { for (f in session.streams.presence) _presence.emit(f) },
            launch { for (f in session.streams.control) _control.emit(f) },
        )
        val beat = heartbeat.start(this)
        val startedNanos = clock.monotonicNanos()
        _session.value = session
        _state.value = ConnectionState.Connected(connection.kind)
        SafeLogger.i(TAG) { "connected over ${connection.kind}" }
        val cause = session.closed.await()
        previousCloseCategory = if (cause == null) session.closeCategory else "transport"
        _session.value = null
        beat.cancel()
        stallWatch.cancel()
        val sameNetwork = connectivity.link.value.let { it.usable && it.networkId == link.networkId }
        heartbeat.onConnectionLost(networkStillUp = sameNetwork && cause != null)
        reader.join()
        pumps.forEach { it.join() }
        SafeLogger.i(TAG) { "session ended (${cause?.javaClass?.simpleName ?: "closed"})" }
        // Backoff resets once a session has proven useful: it lasted, or the gateway acknowledged or delivered traffic
        // on it. On a flaky radio, resets cut short sessions that are moving messages; growing the delay towards 60 s
        // there would stall delivery while the link works. A gateway that accepts and promptly drops (or cleanly closes)
        // connections without answering anything is still retried with growing delays instead of in a tight loop.
        val lasted = clock.monotonicNanos() - startedNanos >= STABLE_SESSION_NANOS
        if (lasted || progressed.get()) backoff.reset()
        val spread = session.restartSpreadMillis
        when {
            spread != null -> awaitRestart(spread)
            cause != null -> failed(cause)
            !lasted -> {
                val delayMillis = backoff.next()
                _state.value = ConnectionState.WaitingToRetry(delayMillis, backoff.attempts)
                sleepOrWake(delayMillis, resettable = true)
            }
        }
    }

    private companion object {
        const val HINT_WINDOW_MS = 4_000L
        val TRANSIENT_HINTS = setOf(
            PresenceUpdate.State.ONLINE,
            PresenceUpdate.State.TYPING,
            PresenceUpdate.State.RECORDING_VOICE,
        )
        const val TAG = "RelayClient"
        const val DELIVERY_BUFFER = 256
        const val SIGNAL_BUFFER = 64
        const val MIN_BREAKER_POLL_MS = 1_000L
        const val MIGRATION_PROBE_MS = 5_000L
        const val FOREGROUND_ACTIVITY_MS = 30_000L
        const val PROBE_MS = 3_000L
        const val PENDING_STALL_MS = 8_000L
        const val MIN_SCARCE_PONG_MS = 45_000L
        const val MAX_SCARCE_PONG_MS = 120_000L
        const val STALLED_SETUP_NANOS = 8_000_000_000L
        const val STABLE_SESSION_NANOS = 30_000_000_000L
        const val MAX_RESTART_SPREAD_MS = 600_000L
        const val FOREGROUND_RESTART_SPREAD_MS = 3_000L
    }
}
