package com.aether.core.network.nqe

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One active round-trip measurement (relay Ping/Pong, HTTP HEAD of `/healthz`). Returns false on failure. */
fun interface RttProbe {
    suspend fun probe(): Boolean
}

/**
 * Active RTT probing for the NQE: probes only while no passive sample is fresh ([NetworkQualityEstimator.needsRttProbe]),
 * so an active chat costs zero extra radio wake-ups. Each probe yields an RTT sample, and a timeout counts as loss.
 */
class ActiveRttProber(
    private val estimator: NetworkQualityEstimator,
    private val probe: RttProbe,
    private val clock: Clock,
    private val intervalMillis: Long = 30_000,
    private val timeoutMillis: Long = 5_000,
) {
    /** Runs one probe now and feeds the result into the estimator. */
    suspend fun probeOnce(): Long? {
        val started = clock.monotonicNanos()
        val ok = try {
            withTimeoutOrNull(timeoutMillis) { probe.probe() } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            SafeLogger.d(TAG) { "probe failed: ${e.javaClass.simpleName}" }
            false
        }
        if (!ok) {
            estimator.recordOutcome(lost = true)
            return null
        }
        val rtt = (clock.monotonicNanos() - started) / NANOS_PER_MILLI
        estimator.recordRtt(rtt)
        estimator.recordOutcome(lost = false)
        return rtt
    }

    /**
     * Probes while [foreground] is true. A cached process nobody is looking at must not wake the radio every
     * [intervalMillis]; traffic it does carry still yields passive samples.
     */
    fun start(scope: CoroutineScope, foreground: Flow<Boolean> = flowOf(true)): Job = scope.launch {
        foreground.distinctUntilChanged().collectLatest { visible ->
            while (visible && isActive) {
                if (!estimator.scarce() && estimator.needsRttProbe()) probeOnce()
                delay(intervalMillis)
            }
        }
    }

    private companion object {
        const val TAG = "RttProber"
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
