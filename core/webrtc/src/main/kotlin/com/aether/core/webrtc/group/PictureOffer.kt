package com.aether.core.webrtc.group

/**
 * Whether we send no more than the small picture of our camera, and the others ask for no more. While somebody asks for a
 * larger one that our uplink cannot carry, the server demands a key frame for it twice a second, and those leave the
 * small picture hardly one frame a second.
 *
 * A small picture shows nothing of what a link could carry. Once [LinkScout] has seen that there is more, WebRTC is told to
 * [look]: it takes that much for granted and finds the rest by itself.
 */
internal class PictureOffer {
    var smallOnly = true
        private set

    /** [LOOK_BPS] is to be tried now. Until [looking] is over the estimate says nothing. */
    var look = false
        private set
    val looking: Boolean get() = sinceLook < SETTLED
    private var sinceLook = SETTLED
    private var secondsFor = 0
    private var wait = FIRST_WAIT

    /**
     * Once a second. [uplinkBps] is the estimate of what we can send, `null` while we send no picture, and [scoutedBps] what
     * [LinkScout] found.
     */
    fun onUplink(uplinkBps: Long?, scoutedBps: Long?) {
        look = false
        if (uplinkBps == null) {
            secondsFor = 0
            return
        }
        secondsFor++
        if (sinceLook < SETTLED) {
            if (++sinceLook == SETTLED && uplinkBps >= ENOUGH_BPS) offer(small = false)
            return
        }
        when {
            !smallOnly && uplinkBps >= LITTLE_BPS -> secondsFor = 0
            !smallOnly && secondsFor >= PATIENCE -> offer(small = true)
            smallOnly && secondsFor >= wait && (scoutedBps ?: 0) >= LinkScout.FAST_BPS -> {
                look = true
                sinceLook = 0
                secondsFor = 0
                wait = (wait * LATER).coerceIn(NEXT_WAIT, MAX_WAIT)
            }
        }
    }

    private fun offer(small: Boolean) {
        smallOnly = small
        secondsFor = 0
        wait = NEXT_WAIT
    }

    /** Another network: nothing is known about it. */
    fun reset() {
        smallOnly = true
        look = false
        sinceLook = SETTLED
        secondsFor = 0
        wait = FIRST_WAIT
    }

    companion object {
        const val LOOK_BPS = 250_000

        /** The small picture, the next one and the voice. */
        private const val ENOUGH_BPS = 200_000
        private const val LITTLE_BPS = 120_000

        // In samples, one a second.
        private const val SETTLED = 3
        private const val PATIENCE = 5
        private const val FIRST_WAIT = 1
        private const val NEXT_WAIT = 300
        private const val LATER = 3
        private const val MAX_WAIT = 1_800
    }
}
