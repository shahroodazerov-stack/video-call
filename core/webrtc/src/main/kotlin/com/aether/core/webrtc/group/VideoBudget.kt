package com.aether.core.webrtc.group

import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.QueueSensor

/**
 * How many pictures of a group call this device asks the server for, and how large. The server sends what was asked for
 * even when the link carries a fraction of it, and then the voice breaks up too. So a call begins with one small picture
 * and asks for more step by step, once a second at most, while nothing waits in line.
 *
 * A step that was too much is taken back at once, with a moment without any picture: a larger one that has begun would
 * otherwise go on until its next key frame gets through. It is tried again after minutes only, because a failure is heard.
 */
class VideoBudget {
    enum class Step(val tiles: Int, val quality: TileQuality) {
        NONE(0, TileQuality.LOW),
        ONE(1, TileQuality.LOW),
        TWO(2, TileQuality.LOW),
        FOUR(4, TileQuality.LOW),
        ALL(Int.MAX_VALUE, TileQuality.LOW),
        MEDIUM(Int.MAX_VALUE, TileQuality.MEDIUM),
        HIGH(Int.MAX_VALUE, TileQuality.HIGH),
    }

    private val queue = QueueSensor()
    private var allowed = Step.ONE
    private var troubledFor = 0
    private var calmFor = 0
    private var heldFor = 0
    private var clearing = 0
    private var failed = false
    private var wait = FIRST_WAIT
    private var roundTrip: Double? = null
    private var measured = false
    private var seconds = 0

    /** What to ask for now. Nothing at first: how fast the link is comes out within a moment. */
    val step: Step get() = if (clearing > 0 || !measured && seconds < UNMEASURED) Step.NONE else allowed

    /** The link carries pictures of a size beside which the voice does not count. */
    val roomy: Boolean get() = step >= Step.MEDIUM

    /**
     * Once a second. [shown] is how many pictures there are to show, [voices] how many people can be heard beside them, and
     * [downBps] what [LinkScout] found out about our downlink. While it is [busy] the line fills for its sake.
     */
    fun onDownlink(metrics: LinkMetrics, shown: Int, voices: Int = 1, downBps: Long? = null, busy: Boolean = false): Step {
        seconds++
        if (downBps != null && !measured) {
            measured = true
            while (allowed > Step.NONE && !fits(allowed, shown, voices, downBps)) allowed = Step.entries[allowed.ordinal - 1]
        }
        val waitMs = queue.update(metrics.roundTripTimeMs)
        roundTrip = metrics.roundTripTimeMs?.let { now -> roundTrip?.let { it + RTT_WEIGHT * (now - it) } ?: now } ?: roundTrip
        val troubled = !busy && (waitMs > QUEUE_MS || metrics.downlinkLossFraction > LOSS)
        if (clearing > 0) {
            // What is still in line is not the fault of the next step.
            if (++clearing > (if (troubled) CLEARING_MOST else CLEARING)) clearing = 0
            return step
        }
        heldFor++
        troubledFor = if (troubled) troubledFor + 1 else 0
        when {
            // One complete picture after a loss fills a slow link for two or three seconds. If all this should fit, that passes.
            troubledFor >= (if (measured) TROUBLED_ALTHOUGH_MEASURED else TROUBLED) -> onTrouble(shown)
            troubled || shown == 0 -> calmFor = 0
            ++calmFor >= patience(shown, voices, downBps) -> grow(shown)
        }
        return step
    }

    private fun onTrouble(shown: Int) {
        val steady = heldFor >= STEADY
        if (heldFor >= FORGIVEN) failed = false
        troubledFor = 0
        calmFor = 0
        heldFor = 0
        // Without a picture on the way it is not the pictures.
        if (allowed == Step.NONE || shown == 0) return
        clearing = 1
        // It went well for a while, so the link had a bad moment: go on as before unless that repeats itself.
        if (steady) return
        wait = when {
            failed -> (wait * LATER).coerceAtMost(MAX_WAIT)
            // It should have fitted.
            measured -> MEASURED_WAIT
            allowed <= Step.ONE -> LAST_WAIT
            else -> FIRST_WAIT
        }
        failed = true
        // What is more than there is to show has not been tried.
        allowed = Step.entries.last { it < allowed && (it.tiles < shown || it.quality < allowed.quality || it == Step.NONE) }
    }

    /** How many calm seconds the next step takes. */
    private fun patience(shown: Int, voices: Int, downBps: Long?): Int {
        val next = next(shown)
        return when {
            next == null || downBps != null && !fits(next, shown, voices, downBps) -> Int.MAX_VALUE
            failed -> wait
            downBps != null -> QUICK
            // Nobody answered. Larger pictures are many times as much.
            next >= Step.MEDIUM -> VERY_FAR
            (roundTrip ?: Double.MAX_VALUE) < NEAR_MS -> NEAR
            else -> FAR
        }
    }

    /** What else was on the way between the two packets makes a link look slower than it is. */
    private fun fits(step: Step, shown: Int, voices: Int, downBps: Long) = downBps * SEEN_LESS >= needs(step, shown, voices)

    private fun needs(step: Step, shown: Int, voices: Int): Long = when (step) {
        Step.HIGH -> HIGH_BPS
        Step.MEDIUM -> LinkScout.FAST_BPS
        else -> voices * VOICE_BPS + minOf(step.tiles, shown) * PICTURE_BPS
    }

    /** One step at a time, of those that make a difference. */
    private fun next(shown: Int): Step? =
        Step.entries.firstOrNull { it > allowed && (allowed.tiles < shown || it.quality > allowed.quality) }

    private fun grow(shown: Int) {
        calmFor = 0
        heldFor = 0
        allowed = next(shown) ?: return
    }

    /** Another network: nothing is known about it. */
    fun reset() {
        queue.reset()
        allowed = Step.ONE
        troubledFor = 0
        calmFor = 0
        heldFor = 0
        clearing = 0
        failed = false
        wait = FIRST_WAIT
        roundTrip = null
        measured = false
        seconds = 0
    }

    private companion object {
        const val QUEUE_MS = 300.0
        const val LOSS = 0.1
        const val RTT_WEIGHT = 0.3

        /** With their headers, and a little room. */
        const val VOICE_BPS = 12_000L
        const val PICTURE_BPS = 34_000L
        const val HIGH_BPS = 500_000L
        const val SEEN_LESS = 1.03

        /** On a slow link even the small packets that measure the round trip take longer. */
        const val NEAR_MS = 220.0

        // In samples, one a second.
        const val UNMEASURED = 6
        const val TROUBLED = 2
        const val TROUBLED_ALTHOUGH_MEASURED = 5
        const val CLEARING = 3
        const val CLEARING_MOST = 15
        const val QUICK = 2
        const val NEAR = 10
        const val FAR = 20
        const val VERY_FAR = 120
        const val STEADY = 30
        const val FORGIVEN = 120
        const val FIRST_WAIT = 300
        const val MEASURED_WAIT = 30

        /** After giving up the last picture. */
        const val LAST_WAIT = 120
        const val LATER = 3
        const val MAX_WAIT = 1_800
    }
}
