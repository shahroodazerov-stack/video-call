package com.aether.core.network.heartbeat

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Inputs the heartbeat needs from its environment. */
interface HeartbeatEnvironment {
    /** Current base interval (profile, transport, Doze) — see [HeartbeatPolicy.baseInterval]. */
    fun baseInterval(): Long

    fun pongBudget(interval: Long): Long = HeartbeatPolicy.pongTimeout(interval)

    fun inboundProgress(window: Long): Boolean = false

    fun allowFinalWindow(): Boolean = false

    fun extendedProgressBudget(): Boolean = false

    val networkId: Long

    /** Sends a Ping and suspends until its Pong; returns false (or throws) when the connection failed. */
    suspend fun ping(): Boolean
}

/**
 * Phase 065 — adaptive keep-alive for one relay connection.
 *
 * Pings only after the connection has been idle (no frame in either direction) for the current interval, so an
 * active chat never pays for keep-alives. A missing pong within [HeartbeatPolicy.pongTimeout] declares the
 * connection dead via [onDead]. Idle deaths feed the [NatTimeoutProber]; RTTs of pongs go to [onRtt].
 */
class HeartbeatController(
    private val env: HeartbeatEnvironment,
    private val prober: NatTimeoutProber,
    private val clock: Clock,
    private val onDead: () -> Unit,
    private val onRtt: (Long) -> Unit = {},
) {
    private val lastActivity = AtomicLong(nowMillis())

    /** Call for every frame sent or received. */
    fun onActivity() = lastActivity.set(nowMillis())

    fun idleMillis(): Long = nowMillis() - lastActivity.get()

    /** Current effective interval (NAT-probed). */
    fun interval(): Long = prober.interval(env.networkId, env.baseInterval())

    /** The connection broke for a reason other than a pong timeout: teach the prober if it was an idle death. */
    fun onConnectionLost(networkStillUp: Boolean) {
        val idle = idleMillis()
        if (networkStillUp && idle >= HeartbeatPolicy.MIN_MILLIS) {
            SafeLogger.i(TAG) { "connection died after ${idle}ms idle; shortening keep-alive" }
            prober.onIdleDeath(env.networkId, env.baseInterval(), idle)
        }
    }

    fun start(scope: CoroutineScope): Job = scope.launch {
        onActivity()
        while (isActive) {
            val interval = interval()
            val wait = interval - idleMillis()
            if (wait > 0) {
                delay(wait)
                continue
            }
            val idleBefore = idleMillis()
            val started = nowMillis()
            val timeout = env.pongBudget(interval)
            val ok = awaitPong(interval, timeout)
            if (!ok) {
                SafeLogger.i(TAG) { "no pong after ${nowMillis() - started}ms; connection is dead" }
                onDead()
                return@launch
            }
            onRtt(nowMillis() - started)
            prober.onHealthyIdle(env.networkId, env.baseInterval(), idleBefore)
            onActivity()
        }
    }

    /** Extend only on fresh inbound progress in each preceding window. Never post a duplicate ping. */
    private suspend fun awaitPong(interval: Long, timeout: Long): Boolean = coroutineScope {
        val probe = async {
            try {
                env.ping()
            } catch (_: java.io.IOException) {
                false
            }
        }
        try {
            val first = withTimeoutOrNull(timeout) { probe.await() }
            if (first != null) return@coroutineScope first
            if (!env.inboundProgress(timeout)) return@coroutineScope false
            // A real frame crossed the link while the probe was outstanding. The old
            // healthy RTT can now be stale. Re-evaluate once without a second ping.
            // An ordered relay can spend a second full window behind an
            // outstanding stream gap. Require application progress before extending.
            val cap = if (env.extendedProgressBudget()) ORDERED_PONG_WAIT_MS else MAX_PONG_WAIT_MS
            val remaining = minOf(env.pongBudget(interval), cap - timeout)
            if (remaining <= 0) return@coroutineScope false
            val second = withTimeoutOrNull(remaining) { probe.await() }
            if (second != null) return@coroutineScope second
            // On a slow path a second inbound frame can precede the pong on the same
            // ordered stream. Require new progress and cap total scheduled waiting.
            if (!env.allowFinalWindow() || !env.inboundProgress(remaining)) return@coroutineScope false
            val grace = minOf(remaining, cap - timeout - remaining)
            grace > 0 && withTimeoutOrNull(grace) { probe.await() } == true
        } finally {
            probe.cancel()
        }
    }

    private fun nowMillis(): Long = clock.monotonicNanos() / NANOS_PER_MILLI

    private companion object {
        const val ORDERED_PONG_WAIT_MS = 440_000L
        const val MAX_PONG_WAIT_MS = 330_000L
        const val TAG = "Heartbeat"
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
