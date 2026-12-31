package com.aether.core.webrtc.stats

/**
 * Tells how long packets wait in line, from how much longer the round trip takes than the shortest one lately. The
 * shortest one creeps up, because a new route may be longer than the last.
 */
class QueueSensor {
    private var idle: Double? = null

    /** Milliseconds beyond what a round trip on this link varies by anyway, 0 when none or unknown. */
    var waitMs = 0.0
        private set

    fun update(rttMs: Double?): Double {
        val rtt = rttMs ?: return waitMs
        val shortest = minOf(rtt, (idle ?: rtt) * CREEP)
        idle = shortest
        waitMs = (rtt - shortest * VARIES_BY).coerceAtLeast(0.0)
        return waitMs
    }

    fun reset() {
        idle = null
        waitMs = 0.0
    }

    private companion object {
        const val CREEP = 1.002
        const val VARIES_BY = 1.5
    }
}
