package com.aether.core.webrtc.degradation

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.LinkMetricsTracker
import com.aether.core.webrtc.util.monotonicMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Supplies a stats snapshot (a `PeerConnection.getStats` or LiveKit publisher stats call). */
fun interface CallStatsSource {
    suspend fun sample(): CallStatsSample?
}

/**
 * Polls [CallStatsSource] every [intervalMs] (1 000 ms per Phase 144), feeds the [AudioFirstDegradationFsm] and
 * publishes both the latest [LinkMetrics] (telemetry badge) and the [DegradationState].
 */
class DegradationMonitor(
    private val source: CallStatsSource,
    private val clock: Clock,
    thresholds: DegradationThresholds = DegradationThresholds(),
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    private val fsm = AudioFirstDegradationFsm(thresholds, clock.monotonicMillis())
    private val tracker = LinkMetricsTracker()
    private val _state = MutableStateFlow(fsm.state)
    val state: StateFlow<DegradationState> = _state.asStateFlow()
    private val _metrics = MutableStateFlow<LinkMetrics?>(null)
    val metrics: StateFlow<LinkMetrics?> = _metrics.asStateFlow()
    private val _latestSample = MutableStateFlow<CallStatsSample?>(null)
    val latestSample: StateFlow<CallStatsSample?> = _latestSample.asStateFlow()
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                pollOnce()
                delay(intervalMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun setProfile(profile: CallNetworkProfile) {
        _state.value = fsm.onProfile(profile, clock.monotonicMillis())
    }

    fun setUserSaver(enabled: Boolean) {
        _state.value = fsm.onUserSaver(enabled, clock.monotonicMillis())
    }

    /** One poll; exposed for deterministic tests. */
    suspend fun pollOnce() {
        val raw = try {
            source.sample()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "stats poll failed" }
            null
        } ?: return
        // Time is taken from the injected clock so replays are deterministic regardless of native timestamps.
        val sample = raw.copy(timestampMs = clock.monotonicMillis())
        _latestSample.value = sample
        val metrics = tracker.update(sample)
        _metrics.value = metrics
        val before = _state.value
        val after = fsm.onMetrics(metrics)
        if (after.phase != before.phase) {
            SafeLogger.i(TAG) { "degradation ${before.phase} -> ${after.phase} (${after.effectiveUplinkBps} bps)" }
        }
        if (after.phase == DegradationPhase.DEGRADING) SafeLogger.d(TAG) { "weak uplink: ${after.effectiveUplinkBps} bps" }
        _state.value = after
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 1_000L
        private const val TAG = "Degradation"
    }
}
