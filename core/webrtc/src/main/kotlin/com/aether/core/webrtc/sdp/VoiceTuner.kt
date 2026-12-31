package com.aether.core.webrtc.sdp

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.QueueSensor

/**
 * Chooses the [VoicePlan] of the voice this device sends, from one [LinkMetrics] a second. Each side decides for what it
 * sends: its bandwidth estimate covers the whole way to the other phone, that phone's slow downlink included.
 *
 * - Every call starts at the floor. What is sent too fast in the first seconds waits in line for half a minute on a slow
 *   link, while a fast one is recognised within seconds: then the voice goes straight to the level that fits.
 * - A link that cannot carry the level goes down at once.
 * - WebRTC lets the estimate grow only a little above what is sent, so voice alone never sees that a link got better. A
 *   calm link is tried soon after its round trip got clearly shorter, and otherwise only every few minutes, because a try
 *   that fails can be heard: first with every packet repeated, which costs less than the next level.
 * - Packets that keep getting lost without waiting in line are the radio's doing: then every packet repeats the one before.
 */
class VoiceTuner(
    profile: CallNetworkProfile,
    /** There is no estimate to go by, so a link with a short round trip is tried within seconds. */
    private val blind: Boolean = false,
) {
    private var best = VoiceLevel.best(profile)
    private var protect = false
    private var level = VoiceLevel.FLOOR
    private var red = false

    private var loss = 0.0
    private val queue = QueueSensor()
    private var fullFor = 0
    private var fitsFor = 0
    private var calmFor = 0
    private var wait = FIRST_WAIT

    /** The round trip lately, and what it was when this level was found to be the most that the link carries. */
    private var roundTrip: Double? = null
    private var roundTripThen: Double? = null

    private enum class Try { NONE, REPEATED, HIGHER }

    private var trying = Try.NONE
    private var triedFor = 0
    private var estimateBefore = 0L

    /** Loss over the last half minute, as far as it was not because of a line. */
    private var radioLoss = 0.0
    private var redWait = 0
    private var redPenalty = RED_WAIT

    /** The link was found too slow for more than the present level, which is not known at the start of a call. */
    var full = false
        private set

    val plan: VoicePlan get() = VoicePlan(if (protect) VoiceLevel.FLOOR else level, red || trying == Try.REPEATED)

    fun onProfile(profile: CallNetworkProfile) {
        val before = best
        best = VoiceLevel.best(profile)
        // A better kind of network is another link: what was measured on the last one says nothing about it.
        if (best > before) restart()
        level = minOf(level, best)
    }

    /** The degradation FSM gave up video to save the voice. */
    fun onProtect(protect: Boolean) {
        if (protect && !this.protect) {
            level = VoiceLevel.FLOOR
            trying = Try.NONE
        }
        this.protect = protect
    }

    /** [videoBps] is the part of the link that the picture needs. */
    fun onMetrics(metrics: LinkMetrics, videoBps: Long = 0): VoicePlan {
        val uplink = metrics.effectiveUplinkBps?.let { (it - videoBps).coerceAtLeast(0) }
        loss += LOSS_WEIGHT * (metrics.uplinkLossFraction - loss)
        val waitMs = queue.update(metrics.roundTripTimeMs)
        val queueing = waitMs > QUEUE_MS
        roundTrip = metrics.roundTripTimeMs?.let { now -> roundTrip?.let { it + RTT_WEIGHT * (now - it) } ?: now } ?: roundTrip
        repeatWhenLossy(queueing, metrics.uplinkLossFraction)
        when {
            trying != Try.NONE -> onTry(uplink, queueing)
            isFull(uplink, queueing) -> onFull(uplink ?: 0)
            else -> onCalm(uplink, queueing, alone = videoBps == 0L)
        }
        return plan
    }

    private fun isFull(uplink: Long?, queueing: Boolean): Boolean {
        val low = uplink != null && (uplink < level.wireBps * CLEARLY || queueing && uplink < level.wireBps)
        return low || queueing && loss > LOW_LOSS
    }

    private fun onFull(uplink: Long) {
        calmFor = 0
        fitsFor = 0
        if (++fullFor < FULL_SAMPLES) return
        fullFor = 0
        full = true
        if (level == VoiceLevel.FLOOR) return
        level = VoiceLevel.entries.lastOrNull { it < level && it.wireBps <= uplink } ?: VoiceLevel.FLOOR
        roundTripThen = null
    }

    private fun onCalm(uplink: Long?, queueing: Boolean, alone: Boolean) {
        fullFor = 0
        if (queueing || loss > LOW_LOSS || protect || level >= best) {
            calmFor = 0
            fitsFor = 0
            return
        }
        // Seen by a probe or by the traffic of the picture.
        val fitting = VoiceLevel.entries.last { it <= best && it.wireBps * ROOM <= (uplink ?: 0) || it == level }
        fitsFor = if (fitting > level) fitsFor + 1 else 0
        if (fitsFor >= FITS_SAMPLES) {
            fitsFor = 0
            calmFor = 0
            level = fitting
            full = false
            return
        }
        calmFor++
        // Only once the line of the last failure is gone does the round trip say something about the link.
        if (calmFor == SETTLED && roundTripThen == null) roundTripThen = roundTrip
        val improved = calmFor >= SETTLED && (roundTrip ?: 0.0) < (roundTripThen ?: 0.0) * SHORTER
        val near = blind && !full && calmFor >= NEAR_WAIT && (roundTrip ?: Double.MAX_VALUE) < NEAR_MS
        if (alone && (near || improved || calmFor >= wait)) {
            calmFor = 0
            begin(Try.REPEATED, uplink)
        }
    }

    private fun begin(what: Try, uplink: Long?) {
        trying = what
        triedFor = 0
        estimateBefore = uplink ?: 0
        if (what == Try.HIGHER) level = VoiceLevel.entries[level.ordinal + 1]
    }

    private fun onTry(uplink: Long?, queueing: Boolean) {
        triedFor++
        val falling = uplink != null && uplink < estimateBefore * FALLING
        if (queueing || loss > HIGH_LOSS || falling) {
            if (trying == Try.HIGHER) level = VoiceLevel.entries[level.ordinal - 1]
            trying = Try.NONE
            full = true
            roundTripThen = null
            wait = (wait * LATER).coerceAtMost(MAX_WAIT)
        } else if (trying == Try.REPEATED && triedFor >= REPEATED_SAMPLES) {
            begin(Try.HIGHER, uplink)
        } else if (trying == Try.HIGHER && triedFor >= HIGHER_SAMPLES) {
            trying = Try.NONE
            full = false
            roundTripThen = null
            wait = NEXT_WAIT
        }
    }

    private fun repeatWhenLossy(queueing: Boolean, lossNow: Double) {
        if (redWait > 0) redWait--
        if (!queueing) radioLoss += RADIO_WEIGHT * (lossNow - radioLoss)
        when {
            red && queueing -> {
                // Repeating made the line longer.
                red = false
                redWait = redPenalty
                redPenalty = (redPenalty * LATER).coerceAtMost(MAX_WAIT)
            }
            red -> red = radioLoss > REPEAT_OFF_LOSS
            else -> red = radioLoss > REPEAT_ON_LOSS && redWait == 0 && !queueing
        }
    }

    private fun restart() {
        queue.reset()
        loss = 0.0
        radioLoss = 0.0
        full = false
        fullFor = 0
        fitsFor = 0
        calmFor = 0
        trying = Try.NONE
        wait = FIRST_WAIT
        roundTrip = null
        roundTripThen = null
        redWait = 0
        redPenalty = RED_WAIT
    }

    private companion object {
        const val LOSS_WEIGHT = 0.3
        const val HIGH_LOSS = 0.06
        const val LOW_LOSS = 0.02
        const val RADIO_WEIGHT = 0.05
        const val REPEAT_ON_LOSS = 0.05
        const val REPEAT_OFF_LOSS = 0.02
        const val QUEUE_MS = 200.0
        const val CLEARLY = 0.8
        const val FALLING = 0.9
        const val ROOM = 1.2
        const val RTT_WEIGHT = 0.1
        const val SHORTER = 0.7

        /** On a slow link even the small packets that measure the round trip take longer. */
        const val NEAR_MS = 220.0

        // In samples, one a second.
        const val FULL_SAMPLES = 2
        const val FITS_SAMPLES = 3
        const val REPEATED_SAMPLES = 8
        const val HIGHER_SAMPLES = 12
        const val SETTLED = 30
        const val FIRST_WAIT = 300
        const val NEAR_WAIT = 5

        /** After a try that went well: there may be more. */
        const val NEXT_WAIT = 30
        const val RED_WAIT = 300
        const val LATER = 3
        const val MAX_WAIT = 1_800
    }
}
