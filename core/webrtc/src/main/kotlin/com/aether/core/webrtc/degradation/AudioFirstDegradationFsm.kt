package com.aether.core.webrtc.degradation

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.QueueSensor

/** Why video is currently paused. */
enum class AudioOnlyReason {
    /** Measured uplink stayed below the low watermark (Phase 144). */
    WEAK_SIGNAL,

    /** The network profile forbids video (2G / offline, §4). */
    NETWORK_PROFILE,

    /** The user tapped "Audio-Only Saver". */
    USER_SAVER,
}

enum class DegradationPhase {
    /** Video may flow. */
    VIDEO,

    /** Link is below the low watermark; still sending video until the hold time elapses. */
    DEGRADING,

    /** Video paused, 6 kbps Opus protected. */
    AUDIO_FIRST,

    /** Link is above the high watermark; still audio-only until the hold time elapses. */
    RECOVERING,
}

/**
 * Output of the FSM, observed by the call session controller and the UI pill.
 *
 * @property videoAllowed whether local video may be sent (UI shows the camera as paused otherwise).
 * @property protectAudio whether Opus must be pinned to the 6 kbps survival floor.
 * @property pill calm status text for the UI ("Weak signal · Voice prioritized"), `null` when nothing to show.
 */
data class DegradationState(
    val phase: DegradationPhase,
    val reason: AudioOnlyReason?,
    val effectiveUplinkBps: Long?,
    val sinceMs: Long,
) {
    val videoAllowed: Boolean get() = phase == DegradationPhase.VIDEO || phase == DegradationPhase.DEGRADING
    val protectAudio: Boolean get() = !videoAllowed && reason != AudioOnlyReason.USER_SAVER
    val pill: String?
        get() = when {
            videoAllowed -> null
            reason == AudioOnlyReason.WEAK_SIGNAL -> PILL_WEAK_SIGNAL
            reason == AudioOnlyReason.NETWORK_PROFILE -> PILL_NETWORK
            else -> PILL_SAVER
        }

    companion object {
        const val PILL_WEAK_SIGNAL = "Weak signal · Voice prioritized"
        const val PILL_NETWORK = "2G network · Audio only"
        const val PILL_SAVER = "Audio-only saver"
    }
}

data class DegradationThresholds(
    val lowWatermarkBps: Long = 33_000,
    val lowHoldMs: Long = 3_000,
    val highWatermarkBps: Long = 60_000,
    val highHoldMs: Long = 5_000,
    val firstRetryMs: Long = 10_000,
    val maxRetryMs: Long = 300_000,
    /** How long a trial may stay below the low watermark while the estimate climbs with the traffic. */
    val trialHoldMs: Long = 15_000,
    /** Video that lasted this long ends a run of failed retries. */
    val steadyMs: Long = 30_000,
    /** How long packets may wait in line before a low estimate is believed. */
    val waitMs: Double = 500.0,
    val lossFraction: Double = 0.08,
    /** An estimate that is believed in any case. */
    val hopelessBps: Long = 12_000,
) {
    init {
        require(highWatermarkBps > lowWatermarkBps) { "hysteresis requires high > low watermark" }
    }
}

/**
 * Deterministic Audio-First Graceful Degradation state machine (Phase 144). Fed one [LinkMetrics] per stats poll
 * (every 1 000 ms); time comes exclusively from the metrics' timestamps, so traces replay identically in tests.
 *
 * - VIDEO → DEGRADING when the effective uplink (bandwidth estimate × (1 − loss)) drops below 33 kbps:
 *   the smallest picture and the leanest voice still fit above that, on a link of 50 kbit/s;
 *   it only counts while packets also wait in line or get lost, or when the estimate leaves no room for a picture at all;
 * - DEGRADING → AUDIO_FIRST once it stayed below for 3 s (any good sample returns to VIDEO);
 * - AUDIO_FIRST → RECOVERING when it rises above 60 kbps; RECOVERING → VIDEO after 5 s above (any dip resets);
 * - AUDIO_FIRST → VIDEO after 10 s as a trial. WebRTC lets the estimate grow only a little above what is being sent, so
 *   6 kbps of voice alone never shows that a link has recovered. A trial has 15 s to climb out of the low range; one
 *   that fails triples the wait, up to 5 minutes;
 * - profile 2G/offline and the user's saver force AUDIO_FIRST immediately and take precedence over measurements.
 */
class AudioFirstDegradationFsm(
    private val thresholds: DegradationThresholds = DegradationThresholds(),
    startMs: Long = 0,
) {
    var state: DegradationState = DegradationState(DegradationPhase.VIDEO, null, null, startMs)
        private set

    private var profile: CallNetworkProfile = CallNetworkProfile.STANDARD_4G
    private var userSaver: Boolean = false

    private var weakPhase: DegradationPhase = DegradationPhase.VIDEO
    private var weakSince: Long = startMs
    private var lastBps: Long? = null
    private var retryMs = thresholds.firstRetryMs
    private var videoSince = startMs

    private val queue = QueueSensor()

    /** The low estimate alone proves nothing: at the limit it swings by half while all packets still arrive in time. */
    private var suffering = false

    /** Video has just been allowed again and the estimate still is what voice alone left it at. */
    private var trial = false

    fun onProfile(profile: CallNetworkProfile, nowMs: Long): DegradationState {
        val wasForced = forced
        this.profile = profile
        return afterForced(wasForced, nowMs)
    }

    fun onUserSaver(enabled: Boolean, nowMs: Long): DegradationState {
        val wasForced = forced
        userSaver = enabled
        return afterForced(wasForced, nowMs)
    }

    private val forced: Boolean get() = userSaver || !profile.allowsVideo

    /** Nothing but voice was sent while video was forced off, so the estimate of that time says nothing: start afresh. */
    private fun afterForced(wasForced: Boolean, nowMs: Long): DegradationState {
        if (wasForced && !forced) {
            retryMs = thresholds.firstRetryMs
            videoSince = nowMs
            trial = true
            move(DegradationPhase.VIDEO, nowMs)
        }
        return publish(nowMs)
    }

    fun onMetrics(metrics: LinkMetrics): DegradationState {
        val now = metrics.timestampMs
        val bps = metrics.effectiveUplinkBps
        lastBps = bps
        val waits = queue.update(metrics.roundTripTimeMs) > thresholds.waitMs
        suffering = metrics.roundTripTimeMs == null || waits || metrics.uplinkLossFraction > thresholds.lossFraction ||
            (bps ?: 0) < thresholds.hopelessBps
        if (bps != null || weakPhase == DegradationPhase.AUDIO_FIRST) step(bps ?: 0, now)
        return publish(now)
    }

    private fun step(bps: Long, now: Long) {
        val low = bps < thresholds.lowWatermarkBps && suffering
        val high = bps > thresholds.highWatermarkBps
        if (!low) trial = false
        when (weakPhase) {
            DegradationPhase.VIDEO -> if (low) move(DegradationPhase.DEGRADING, now)
            DegradationPhase.DEGRADING -> when {
                !low -> move(DegradationPhase.VIDEO, now)
                now - weakSince >= (if (trial) thresholds.trialHoldMs else thresholds.lowHoldMs) -> {
                    if (now - videoSince >= thresholds.steadyMs) retryMs = thresholds.firstRetryMs
                    move(DegradationPhase.AUDIO_FIRST, now)
                }
            }
            DegradationPhase.AUDIO_FIRST -> when {
                high -> move(DegradationPhase.RECOVERING, now)
                now - weakSince >= retryMs -> {
                    retryMs = (retryMs * LATER).coerceAtMost(thresholds.maxRetryMs)
                    videoSince = now
                    trial = true
                    move(DegradationPhase.VIDEO, now)
                }
            }
            DegradationPhase.RECOVERING -> when {
                !high -> move(DegradationPhase.AUDIO_FIRST, now)
                now - weakSince >= thresholds.highHoldMs -> {
                    videoSince = now
                    move(DegradationPhase.VIDEO, now)
                }
            }
        }
    }

    private fun move(phase: DegradationPhase, now: Long) {
        weakPhase = phase
        weakSince = now
    }

    private fun publish(now: Long): DegradationState {
        val (phase, reason) = when {
            !profile.allowsVideo -> DegradationPhase.AUDIO_FIRST to AudioOnlyReason.NETWORK_PROFILE
            userSaver -> DegradationPhase.AUDIO_FIRST to AudioOnlyReason.USER_SAVER
            weakPhase == DegradationPhase.AUDIO_FIRST || weakPhase == DegradationPhase.RECOVERING ->
                weakPhase to AudioOnlyReason.WEAK_SIGNAL
            else -> weakPhase to null
        }
        val since = if (phase == state.phase && reason == state.reason) state.sinceMs else now
        state = DegradationState(phase, reason, lastBps, since)
        return state
    }

    private companion object {
        const val LATER = 3
    }
}
