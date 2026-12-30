package com.aether.core.webrtc.video

/**
 * Picture sizes of the camera in a one-to-one call. [fromBps] is the bandwidth estimate a size needs; [maxBitrateBps]
 * lies above it, because the estimate only grows with what is sent and would never reach the next size otherwise.
 */
enum class VideoSize(val height: Int, val fps: Int, val maxBitrateBps: Int, val fromBps: Long) {
    P144(144, 7, 50_000, 0),
    P180(180, 10, 120_000, 70_000),
    P240(240, 15, 260_000, 150_000),
    P360(360, 20, 600_000, 330_000),
    P480(480, 24, 1_000_000, 750_000),
    P720(720, 30, 1_500_000, 1_200_000),
}

/**
 * Follows the connection with the size of the picture: smaller at once when the link gets slower, larger only after it
 * has been good for a while. Fed one estimate a second.
 */
class VideoLadder {
    var size = VideoSize.P240
        private set
    private var goodFor = 0

    /** Returns the new size if it changed. */
    fun onUplink(bps: Long): VideoSize? {
        val before = size
        val larger = VideoSize.entries.getOrNull(size.ordinal + 1)
        when {
            bps < size.fromBps * SMALLER_BELOW -> {
                size = VideoSize.entries.last { it.fromBps <= bps.coerceAtLeast(0) }
                goodFor = 0
            }
            larger != null && bps >= larger.fromBps * LARGER_ABOVE -> if (++goodFor >= LARGER_AFTER) {
                size = larger
                goodFor = 0
            }
            else -> goodFor = 0
        }
        return size.takeIf { it != before }
    }

    private companion object {
        const val SMALLER_BELOW = 0.85
        const val LARGER_ABOVE = 1.1
        const val LARGER_AFTER = 4
    }
}

/** The plan with its picture no larger than [size], in one layer, which is all that a call between two phones uses. */
fun VideoSendPlan.fittedTo(size: VideoSize): VideoSendPlan {
    val top = topLayer() ?: return this
    if (content != VideoContentKind.CAMERA || size == VideoSize.entries.last()) return this
    val height = minOf(top.height, size.height)
    val fitted = top.copy(
        width = captureWidth * height / captureHeight / 2 * 2,
        height = height,
        scaleResolutionDownBy = captureHeight.toDouble() / height,
        maxFramerate = minOf(top.maxFramerate, size.fps),
        maxBitrateBps = minOf(top.maxBitrateBps, size.maxBitrateBps),
    )
    return copy(layers = listOf(fitted))
}
