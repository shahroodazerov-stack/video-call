package com.aether.core.network.transport

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Phase 063 — connection establishment with automatic fallback.
 *
 * The QUIC/HTTP3 stream ([primary]) is tried first. If it has not connected within [fallbackDelayMillis] (1.5 s —
 * UDP silently dropped by a firewall looks exactly like a slow handshake) or fails outright, the TLS WebSocket
 * ([fallback]) is started in parallel and whichever connects first wins; the loser is closed. When QUIC fails on a
 * network it is skipped there for [quicPenaltyMillis] so later reconnects go straight to the WebSocket.
 * Unauthorized errors are never masked by the fallback: they surface immediately so the token gets refreshed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AetherTransportSocket(
    private val primary: FrameConnector?,
    private val fallback: FrameConnector,
    private val clock: Clock,
    private val fallbackDelayMillis: Long = DEFAULT_FALLBACK_DELAY_MS,
    private val quicPenaltyMillis: Long = DEFAULT_QUIC_PENALTY_MS,
    private val slowFallback: FrameConnector = fallback,
    private val deferLargeHandshake: Boolean = false,
    private val startupProbe: FrameConnector? = null,
    private val startupStalled: suspend (Long) -> Boolean = { false },
    private val stealthConnector: FrameConnector? = null,
    private val useStealth: () -> Boolean = { false },
) {
    private val lock = Any()
    private val primaryBrokenUntil = HashMap<Long, Long>()

    suspend fun connect(bearerToken: String, networkId: Long = 0, scarce: Boolean = false): FrameConnection = supervisorScope {
        if (stealthConnector != null && useStealth()) {
            return@supervisorScope stealthConnector.connect(bearerToken)
        }
        val quic = primary
        val tls = if (scarce) slowFallback else fallback
        if (quic == null || primaryPenalized(networkId)) return@supervisorScope tls.connect(bearerToken)
        // Never race two handshakes behind a gateway request that is already slow.
        // Retry decisions still belong to the relay loop and authentication errors propagate.
        if (!scarce && startupStalled(networkId)) return@supervisorScope slowFallback.connect(bearerToken)
        // Avoid a competing Initial on paths where even a single handshake is expensive.
        if (scarce) {
            val began = clock.monotonicNanos()
            try {
                return@supervisorScope tls.connect(bearerToken)
            } catch (error: TransportException) {
                if (error is TransportUnauthorizedException) throw error
                // A long failed handshake can leave TCP bytes queued on the path. Give
                // the relay loop control of backoff before sending a new QUIC flight.
                // A fast refusal still permits an immediate change of transport.
                if (deferLargeHandshake && (clock.monotonicNanos() - began) / NANOS_PER_MILLI >= fallbackDelayMillis) {
                    throw error
                }
                return@supervisorScope quic.connect(bearerToken)
            }
        }
        if (startupProbe != null) {
            try {
                return@supervisorScope startupProbe.connect(bearerToken)
            } catch (_: PreferQuic) {
                // The TCP probe finished quickly, before any TLS or credential exchange.
            }
        }
        val first = async { quic.connect(bearerToken) }
        withTimeoutOrNull(fallbackDelayMillis) { first.join() }
        if (first.isCompleted) {
            val error = first.getCompletionExceptionOrNull() ?: return@supervisorScope first.getCompleted()
            if (error is TransportUnauthorizedException || error !is Exception) throw error
            penalize(networkId, error)
            return@supervisorScope fallback.connect(bearerToken)
        }
        // Still handshaking after 1.5 s: race the WebSocket against it.
        val second = async { fallback.connect(bearerToken) }
        race(first, second, networkId)
    }

    private suspend fun race(first: Deferred<FrameConnection>, second: Deferred<FrameConnection>, networkId: Long): FrameConnection {
        val pending = mutableListOf(first, second)
        var lastError: Throwable? = null
        while (pending.isNotEmpty()) {
            val done = select { pending.forEach { d -> d.onJoin { d } } }
            pending.remove(done)
            val error = done.getCompletionExceptionOrNull()
            if (error == null) {
                pending.forEach { it.discard() }
                if (done === second) penalize(networkId, TransportException("QUIC slower than ${fallbackDelayMillis}ms"))
                return done.getCompleted()
            }
            if (error is TransportUnauthorizedException) {
                pending.forEach { it.discard() }
                throw error
            }
            if (done === first) penalize(networkId, error)
            lastError = error
        }
        throw lastError as? TransportException ?: TransportException("no transport could connect", lastError)
    }

    /** Cancels a losing attempt, closing its connection if it managed to connect anyway. */
    private fun Deferred<FrameConnection>.discard() {
        cancel()
        if (isCompleted && getCompletionExceptionOrNull() == null) getCompleted().close("lost the transport race")
    }

    private fun primaryPenalized(networkId: Long): Boolean = synchronized(lock) {
        val until = primaryBrokenUntil[networkId] ?: return false
        if (clock.monotonicNanos() / NANOS_PER_MILLI >= until) {
            primaryBrokenUntil.remove(networkId)
            false
        } else {
            true
        }
    }

    private fun penalize(networkId: Long, cause: Throwable?) = synchronized(lock) {
        SafeLogger.i(TAG) { "QUIC stream unusable on network, using WebSocket fallback (${cause?.javaClass?.simpleName})" }
        primaryBrokenUntil[networkId] = clock.monotonicNanos() / NANOS_PER_MILLI + quicPenaltyMillis
    }

    /** Forgets QUIC penalties (e.g. the user switched networks and back, or a new app version shipped). */
    fun resetPenalties() = synchronized(lock) { primaryBrokenUntil.clear() }

    companion object {
        const val DEFAULT_FALLBACK_DELAY_MS = 1_500L
        const val DEFAULT_QUIC_PENALTY_MS = 5 * 60_000L
        private const val TAG = "TransportSocket"
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

internal class PreferQuic : TransportException("fast TCP probe completed before authentication")
