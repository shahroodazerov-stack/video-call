package com.aether.core.network.retry

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock

/**
 * Half-open circuit breaker protecting the gateway from reconnect storms (Phase 066).
 *
 * - CLOSED: attempts flow; [failureThreshold] consecutive failures open the circuit.
 * - OPEN: attempts are refused for the cool-down ([openMillis], doubling on every re-open up to [maxOpenMillis]);
 *   a server `RATE_LIMITED` hint can open it explicitly for the server-chosen time.
 * - HALF_OPEN: after the cool-down exactly one trial attempt is allowed; success closes the circuit (and resets the
 *   cool-down), failure re-opens it.
 */
class CircuitBreaker(
    private val clock: Clock,
    private val failureThreshold: Int = DEFAULT_THRESHOLD,
    private val openMillis: Long = DEFAULT_OPEN_MS,
    private val maxOpenMillis: Long = DEFAULT_MAX_OPEN_MS,
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    private val lock = Any()
    private var state = State.CLOSED
    private var failures = 0
    private var openUntil = 0L
    private var currentOpen = openMillis
    private var trialInFlight = false

    fun state(): State = synchronized(lock) {
        refresh()
        state
    }

    /** Milliseconds until an attempt is allowed (0 = now). */
    fun remainingOpenMillis(): Long = synchronized(lock) {
        refresh()
        if (state == State.OPEN) openUntil - now() else 0
    }

    /** Asks permission for one attempt; in HALF_OPEN only a single trial is granted. */
    fun tryAcquire(): Boolean = synchronized(lock) {
        refresh()
        when (state) {
            State.CLOSED -> true
            State.OPEN -> false
            State.HALF_OPEN -> if (trialInFlight) false else true.also { trialInFlight = true }
        }
    }

    fun onSuccess() = synchronized(lock) {
        state = State.CLOSED
        failures = 0
        currentOpen = openMillis
        trialInFlight = false
    }

    /**
     * Gives back an acquired attempt that says nothing about the gateway (e.g. it failed because the device lost its
     * network). Without this a HALF_OPEN trial abandoned that way would stay "in flight" and refuse every later
     * attempt.
     */
    fun release() = synchronized(lock) {
        trialInFlight = false
    }

    fun onFailure() = synchronized(lock) {
        refresh()
        trialInFlight = false
        when (state) {
            State.HALF_OPEN -> open(minOf(currentOpen * 2, maxOpenMillis))
            State.CLOSED -> if (++failures >= failureThreshold) open(currentOpen)
            State.OPEN -> Unit
        }
    }

    /** Server asked us to back off (`ServerError.RATE_LIMITED` with `retry_after_ms`). */
    fun trip(retryAfterMillis: Long) = synchronized(lock) {
        open(retryAfterMillis.coerceIn(openMillis, maxOpenMillis))
    }

    private fun open(duration: Long) {
        state = State.OPEN
        currentOpen = duration
        openUntil = now() + duration
        failures = 0
        SafeLogger.w(TAG) { "circuit open for ${duration}ms" }
    }

    private fun refresh() {
        if (state == State.OPEN && now() >= openUntil) {
            state = State.HALF_OPEN
            trialInFlight = false
        }
    }

    private fun now(): Long = clock.monotonicNanos() / NANOS_PER_MILLI

    companion object {
        const val DEFAULT_THRESHOLD = 5
        const val DEFAULT_OPEN_MS = 30_000L
        const val DEFAULT_MAX_OPEN_MS = 5 * 60_000L
        private const val TAG = "CircuitBreaker"
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
