package com.aether.core.webrtc.sdp

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.LinkMetrics

/**
 * Chooses the [VoicePlan] of the voice this device sends, from one [LinkMetrics] a second. Each side decides for what it
 * sends: its bandwidth estimate covers the whole way to the other phone, that phone's slow downlink included.
 *
 * - A link that cannot carry the level (the estimate is below its cost, or packets are lost while they queue up) goes
 *   down at once to the level that fits.
 * - WebRTC lets the estimate grow only a little above what is sent, so a voice call never sees that a link got better: a
 *   calm link is tried one level up after a while, judged by delay and loss alone. A try that fails doubles the wait.
 * - Packets lost without queueing are the radio's doing: then every packet repeats the one before.
 */
class VoiceTuner(profile: CallNetworkProfile) {
    private var best = VoiceLevel.best(profile)
    private var protect = false
    private var level = best
    private var red = false

    private var loss = 0.0
    private var idleRtt: Double? = null
    private var fullFor = 0
    private var calmFor = 0
    private var wait = FIRST_WAIT
    private var tryLeft = 0

    val plan: VoicePlan get() = VoicePlan(if (protect) VoiceLevel.FLOOR else level, red)

    fun onProfile(profile: CallNetworkProfile) {
        val before = best
        best = VoiceLevel.best(profile)
        // A better kind of network is another link: what was measured on the last one says nothing about it.
        if (best > before) restart()
        level = if (best > before) best else minOf(level, best)
    }

    /** The degradation FSM gave up video to save the voice. */
    fun onProtect(protect: Boolean) {
        this.protect = protect
        if (protect) level = VoiceLevel.FLOOR
    }

    /** [videoBps] is the part of the link that the picture needs. */
    fun onMetrics(metrics: LinkMetrics, videoBps: Long = 0): VoicePlan {
        val uplink = metrics.effectiveUplinkBps?.let { (it - videoBps).coerceAtLeast(0) }
        loss += LOSS_WEIGHT * (metrics.uplinkLossFraction - loss)
        val queueing = isQueueing(metrics.roundTripTimeMs)
        red = if (red) loss > RED_OFF_LOSS && !queueing else loss > RED_ON_LOSS && !queueing

        val full = if (tryLeft > 0) {
            queueing || loss > FULL_LOSS
        } else {
            queueing && loss > RED_OFF_LOSS || (uplink ?: Long.MAX_VALUE) < level.wireBps
        }
        if (tryLeft > 0) tryLeft--
        if (full) onFull(uplink ?: 0) else onCalm(queueing)
        return plan
    }

    private fun onFull(uplink: Long) {
        calmFor = 0
        if (++fullFor < FULL_SAMPLES || level == VoiceLevel.FLOOR) return
        fullFor = 0
        if (tryLeft > 0) wait = (wait * 2).coerceAtMost(MAX_WAIT)
        tryLeft = 0
        level = VoiceLevel.entries.lastOrNull { it < level && it.wireBps <= uplink } ?: VoiceLevel.FLOOR
    }

    private fun onCalm(queueing: Boolean) {
        fullFor = 0
        if (queueing || loss > RED_OFF_LOSS || protect || level >= best) {
            calmFor = 0
            return
        }
        if (++calmFor < wait) return
        calmFor = 0
        level = VoiceLevel.entries[level.ordinal + 1]
        tryLeft = TRY_SAMPLES
    }

    /** Whether packets wait in line: the round trip is well above the shortest one. A new route makes that one longer. */
    private fun isQueueing(rttMs: Double?): Boolean {
        val rtt = rttMs ?: return false
        val idle = minOf(rtt, (idleRtt ?: rtt) * IDLE_CREEP)
        idleRtt = idle
        return rtt > idle * QUEUE_FACTOR + QUEUE_MS
    }

    private fun restart() {
        idleRtt = null
        loss = 0.0
        fullFor = 0
        calmFor = 0
        tryLeft = 0
        wait = FIRST_WAIT
    }

    private companion object {
        const val LOSS_WEIGHT = 0.3
        const val RED_ON_LOSS = 0.06
        const val RED_OFF_LOSS = 0.02
        const val FULL_LOSS = 0.10
        const val QUEUE_FACTOR = 1.5
        const val QUEUE_MS = 200.0
        const val IDLE_CREEP = 1.005

        // In samples, one a second.
        const val FULL_SAMPLES = 2
        const val TRY_SAMPLES = 12
        const val FIRST_WAIT = 20
        const val MAX_WAIT = 160
    }
}
