package com.aether.core.network.nqe

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Tuning of [NetworkQualityEstimator]; defaults follow master spec §4. */
data class NqeConfig(
    val rttAlpha: Double = 0.25,
    val throughputAlpha: Double = 0.3,
    /** Transfers smaller than this say more about latency than bandwidth and are ignored for throughput. */
    val minThroughputSampleBytes: Long = 16 * 1024,
    /** Measured throughput older than this falls back to the platform estimate. */
    val throughputStaleMillis: Long = 120_000,
    val rttStaleMillis: Long = 90_000,
    /** A worse profile must persist this long before it is published (OFFLINE is always immediate). */
    val downgradeDwellMillis: Long = 3_000,
    /** A better profile must persist this long, under [upgradeBias]-tightened thresholds, before promotion. */
    val upgradeDwellMillis: Long = 10_000,
    val upgradeBias: Double = 0.2,
    val lossWindow: Int = LossWindow.DEFAULT_CAPACITY,
    val tickMillis: Long = 1_000,
    /** Off where connecting is slow by design (through Tor) and so says nothing about the link. */
    val slowSetupMeansScarce: Boolean = true,
)

/**
 * Phase 061 — Network Quality Estimator.
 *
 * Fuses `ConnectivityManager` capabilities ([onLinkChanged]), passive and active RTT samples ([recordRtt]),
 * EWMA throughput of real transfers ([recordTransfer]) and loss counters ([recordOutcome]) into [profile].
 * Every handover (new `networkId`) resets the measurements, because the old link's RTT/loss says nothing about
 * the new one. Classification applies hysteresis: downgrades need [NqeConfig.downgradeDwellMillis] of evidence,
 * upgrades need [NqeConfig.upgradeDwellMillis] under tightened thresholds; losing the network is immediate.
 *
 * Thread-safe; all inputs are cheap and may be called from any thread (OkHttp/Cronet callbacks, the socket).
 */
class NetworkQualityEstimator(
    private val clock: Clock,
    private val config: NqeConfig = NqeConfig(),
) {
    private val lock = Any()
    private val rtt = Ewma(config.rttAlpha)
    private val throughput = Ewma(config.throughputAlpha)
    private val loss = LossWindow(config.lossWindow)
    private var link = LinkSnapshot.NONE
    private var lastRttAt: Long? = null
    private var lastThroughputAt: Long? = null
    private var acknowledgedBits = 0.0
    private var activeMillis = 0L
    private var observations = 0
    private var lastAckAt: Long? = null
    private var measuredAt: Long? = null
    private var stalledAt: Long? = null
    private class Setup(val started: Long)

    private var pendingSetup: Setup? = null
    private var setupAt: Long? = null
    private var setupMillis = 0L
    private var slowReplyAt: Long? = null
    private var slowReplyMillis = 0L
    private var quickReplies = 0
    private var goodput: Double? = null
    private val replies = ReplyWindow()

    /** Useful reply bytes per active request interval. Excludes unsolicited frames and idle time. */
    fun replyBitsPerSecond(): Double? = synchronized(lock) {
        replies.rate.takeIf { fresh(replies.measuredAt, now(), config.throughputStaleMillis) }
    }

    /** Relay payload goodput, including time waiting for the reply. Never a raw IP rate. */
    fun relayBitsPerSecond(): Double? = synchronized(lock) {
        goodput?.takeIf { fresh(measuredAt, now(), config.throughputStaleMillis) }
    }

    private val manual = MutableStateFlow(false)
    val preferText: StateFlow<Boolean> = manual.asStateFlow()

    /** Session preference only. Never inject a synthetic sample or mark an offline link usable. */
    fun preferText(enabled: Boolean) {
        manual.value = enabled
    }

    /** Temporary scheduling hint only. Failed setup is evidence of a stall, not a rate measurement. */
    fun recordStall(networkId: Long) = synchronized(lock) {
        if (link.usable && link.networkId == networkId) stalledAt = now()
    }

    /** Scope the live setup hint to one attempt. A slow handshake can outlive the previous stall sample. */
    internal suspend fun <T> duringSetup(networkId: Long, connect: suspend () -> T): T {
        val attempt = Setup(now())
        synchronized(lock) {
            if (link.usable && link.networkId == networkId) pendingSetup = attempt
        }
        try {
            return connect()
        } finally {
            synchronized(lock) {
                if (pendingSetup === attempt) pendingSetup = null
            }
        }
    }

    /** Completed setup is a scheduling hint, never a payload rate or a ping observation. */
    fun recordRelaySetup(networkId: Long, elapsedMillis: Long) = synchronized(lock) {
        if (config.slowSetupMeansScarce && link.usable && link.networkId == networkId && elapsedMillis >= 0L) {
            setupAt = if (elapsedMillis >= SLOW_SETUP_MS) now() else null
            setupMillis = elapsedMillis
            quickReplies = 0
        }
    }

    private fun recentSetup(time: Long) = if (fresh(setupAt, time, config.throughputStaleMillis)) setupMillis else 0L

    fun scarce(networkId: Long = metrics.value.link.networkId): Boolean = synchronized(lock) {
        val time = now()
        val slow = (relayBitsPerSecond() ?: Double.MAX_VALUE) < SCARCE_BPS
        val delayed = fresh(lastRttAt, time, config.rttStaleMillis) && (rtt.value ?: 0.0) >= LONG_RTT_MS
        val connecting = pendingSetup?.let { time - it.started >= SLOW_SETUP_MS } == true
        val stalled = connecting || fresh(stalledAt, time, config.throughputStaleMillis) || slowReply(time) > 0
        link.usable && link.networkId == networkId && (manual.value || slow || delayed || stalled || recentSetup(time) > 0L)
    }

    /**
     * Choose once before a durable send. Relay goodput already includes reply time, so use
     * the slower estimate rather than charging latency twice. A stall alone adds no grace.
     */
    fun relayBudgetMillis(frameBytes: Int, baseline: Long): Long = synchronized(lock) {
        if (frameBytes <= 0 || !scarce(link.networkId)) return@synchronized baseline
        val delay = rtt.value?.takeIf { fresh(lastRttAt, now(), config.rttStaleMillis) } ?: 0.0
        val service = relayBitsPerSecond()?.takeIf { it > 0.0 }?.let {
            frameBytes * BITS_PER_BYTE * MILLIS_PER_SECOND / it
        } ?: 0.0
        val estimate = maxOf(delay, service, slowReply(now()).toDouble()) * REPLY_WINDOWS
        maxOf(baseline, maxOf(estimate.toLong(), recentSetup(now())).coerceAtMost(MAX_RELAY_BUDGET_MS))
    }

    // A delayed acknowledgement is a latency observation even when another request overlaps
    // it. Keep it separate from throughput to avoid treating a sparse message as saturation.
    private fun slowReply(time: Long) = if (fresh(slowReplyAt, time, config.throughputStaleMillis)) slowReplyMillis else 0L

    private fun observeDelay(time: Long, elapsed: Long) {
        if (elapsed >= LONG_RTT_MS) {
            if (elapsed >= slowReply(time)) {
                slowReplyAt = time
                slowReplyMillis = elapsed
            }
            quickReplies = 0
        } else {
            quickReplies++
            if (quickReplies >= MIN_OBSERVATIONS) {
                setupAt = null
                slowReplyAt = null
                quickReplies = 0
            }
        }
    }

    /** Count only non-overlapping samples. Idle gaps between submissions never enter the denominator. */
    fun acknowledged(networkId: Long, bytes: Int, elapsedMillis: Long, replyBytes: Int = 0) = synchronized(lock) {
        val time = now()
        if (!link.usable || networkId != link.networkId || bytes <= 0 || elapsedMillis <= 0) return@synchronized
        observeDelay(time, elapsedMillis)
        if (!fresh(lastAckAt, time, config.throughputStaleMillis)) resetAcknowledgements()
        if (time - elapsedMillis < (lastAckAt ?: Long.MIN_VALUE)) return@synchronized
        lastAckAt = time
        if (replyBytes > 0) {
            if (!fresh(replies.lastAt, time, config.throughputStaleMillis)) replies.reset()
            replies.add(replyBytes, elapsedMillis, time)
        }
        acknowledgedBits += bytes * BITS_PER_BYTE
        activeMillis += elapsedMillis
        observations++
        if (observations >= MIN_OBSERVATIONS && acknowledgedBits >= MIN_BITS) {
            measuredAt = time
            goodput = acknowledgedBits * MILLIS_PER_SECOND / activeMillis
            observations = 0
            acknowledgedBits = 0.0
            activeMillis = 0L
        }
    }

    private fun resetAcknowledgements() {
        lastAckAt = null
        goodput = null
        replies.reset()
        observations = 0
        acknowledgedBits = 0.0
        activeMillis = 0L
    }

    private class ReplyWindow {
        var rate: Double? = null
        var measuredAt: Long? = null
        var lastAt: Long? = null
        private var bits = 0.0
        private var count = 0
        private var millis = 0L

        fun add(bytes: Int, elapsed: Long, time: Long) {
            bits += bytes * BITS_PER_BYTE
            millis += elapsed
            count++
            if (count >= MIN_OBSERVATIONS && bits >= MIN_BITS) {
                val sample = bits * MILLIS_PER_SECOND / millis
                reset()
                rate = sample
                measuredAt = time
            }
            lastAt = time
        }

        fun reset() {
            rate = null
            measuredAt = null
            lastAt = null
            bits = 0.0
            millis = 0L
            count = 0
        }
    }

    private var candidate = NetworkProfile.OFFLINE
    private var candidateSince = 0L

    private val _profile = MutableStateFlow(NetworkProfile.OFFLINE)
    private val _metrics = MutableStateFlow(NetworkMetrics.OFFLINE)

    /** The published, hysteresis-filtered profile. */
    val profile: StateFlow<NetworkProfile> = _profile.asStateFlow()

    /** Raw fused metrics (for the telemetry pill and diagnostics). */
    val metrics: StateFlow<NetworkMetrics> = _metrics.asStateFlow()

    fun onLinkChanged(snapshot: LinkSnapshot) = synchronized(lock) {
        if (snapshot.networkId != link.networkId || !snapshot.usable) {
            resetAcknowledgements()
            pendingSetup = null
            setupAt = null
            stalledAt = null
            slowReplyAt = null
            quickReplies = 0
            rtt.reset()
            throughput.reset()
            loss.reset()
            lastRttAt = null
            lastThroughputAt = null
        }
        link = snapshot
        evaluateLocked()
    }

    /** One round-trip sample (ping/pong, request → first byte, QUIC smoothed RTT). */
    fun recordRtt(millis: Long) = synchronized(lock) {
        if (millis < 0 || !link.usable) return@synchronized
        val time = now()
        // A fresh pong must not revive the EWMA of an expired slow path.
        if (!fresh(lastRttAt, time, config.rttStaleMillis)) rtt.reset()
        rtt.add(millis.toDouble())
        lastRttAt = time
        evaluateLocked()
    }

    /**
     * A round trip over a longer path, such as a call to another phone. Our link is part of that path, so it cannot be
     * slower: this only corrects an estimate that is too high, and a far-away peer never makes the link look bad.
     *
     * The correction is taken whole. Averaged in, one ping that waited out a jam kept the link at 2G long enough to
     * pause a call's video after the jam had cleared.
     */
    fun recordRttUpperBound(millis: Long) = synchronized(lock) {
        val time = now()
        if (millis < 0 || !link.usable || !fresh(lastRttAt, time, config.rttStaleMillis)) return@synchronized
        if ((rtt.value ?: return@synchronized) < millis) return@synchronized
        rtt.reset()
        rtt.add(millis.toDouble())
        lastRttAt = time
        evaluateLocked()
    }

    /** A completed transfer of [bytes] that took [durationMillis] of wire time. */
    fun recordTransfer(bytes: Long, durationMillis: Long) = synchronized(lock) {
        if (bytes < config.minThroughputSampleBytes || durationMillis <= 0 || !link.usable) return@synchronized
        throughput.add(bytes * BITS_PER_BYTE / durationMillis.toDouble()) // bits per ms == kbps
        lastThroughputAt = now()
        evaluateLocked()
    }

    /** Outcome of a probe or acknowledged frame: [lost] for a timeout / retransmission / missing ack. */
    fun recordOutcome(lost: Boolean) = synchronized(lock) {
        if (!link.usable) return@synchronized
        loss.record(lost)
        evaluateLocked()
    }

    /** True when no RTT sample is fresh, i.e. an active probe would add information. */
    fun needsRttProbe(): Boolean = synchronized(lock) {
        val last = lastRttAt
        link.usable && (last == null || now() - last > config.rttStaleMillis / 3)
    }

    /** Re-evaluates dwell timers; called by [start]'s ticker and by tests after advancing a fake clock. */
    fun evaluate() = synchronized(lock) { evaluateLocked() }

    /** Starts the dwell ticker in [scope]; cancel the returned job to stop. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            delay(config.tickMillis)
            evaluate()
        }
    }

    private fun evaluateLocked() {
        val now = now()
        val fused = fuse(now)
        _metrics.value = fused
        val current = _profile.value
        val raw = ProfileClassifier.classify(fused)
        val target = when {
            raw == NetworkProfile.OFFLINE -> raw
            raw > current -> minOf(raw, ProfileClassifier.classify(fused, config.upgradeBias)).coerceAtLeast(current)
            else -> raw
        }
        if (target == current) {
            candidate = current
            return
        }
        if (target != candidate) {
            candidate = target
            candidateSince = now
        }
        val dwell = when {
            target == NetworkProfile.OFFLINE || current == NetworkProfile.OFFLINE -> 0L
            target < current -> config.downgradeDwellMillis
            else -> config.upgradeDwellMillis
        }
        if (now - candidateSince >= dwell) {
            SafeLogger.i(TAG) {
                "profile $current -> $target (kbps=${fused.throughputKbps} rtt=${fused.rttMillis} loss=${fused.lossRatio})"
            }
            _profile.value = target
        }
    }

    private fun fuse(now: Long): NetworkMetrics {
        if (!link.usable) return NetworkMetrics(link, null, null, null)
        val measured = throughput.value?.takeIf { fresh(lastThroughputAt, now, config.throughputStaleMillis) }
        val platform = link.downstreamKbps.takeIf { it > 0 }?.toDouble()
        val rttValue = rtt.value?.takeIf { fresh(lastRttAt, now, config.rttStaleMillis) }
        return NetworkMetrics(link, measured ?: platform, rttValue, loss.ratio())
    }

    private fun fresh(at: Long?, now: Long, maxAge: Long): Boolean = at != null && now - at <= maxAge

    private fun now(): Long = clock.monotonicNanos() / NANOS_PER_MILLI

    private companion object {
        const val SLOW_SETUP_MS = 8_000L
        const val REPLY_WINDOWS = 3.0
        const val MAX_RELAY_BUDGET_MS = 270_000L
        const val SCARCE_BPS = 1_000.0
        const val LONG_RTT_MS = 4_000.0
        const val MIN_OBSERVATIONS = 3
        const val MIN_BITS = 2_048
        const val MILLIS_PER_SECOND = 1_000.0
        const val TAG = "Nqe"
        const val BITS_PER_BYTE = 8.0
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
