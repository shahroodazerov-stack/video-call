package com.aether.core.media.trim

import androidx.compose.runtime.Immutable
import com.aether.core.media.video.VideoPreset
import kotlin.math.roundToLong

/** What the trimmer exports. */
enum class TrimOutput { VIDEO, GIF, WEBP }

/** Selected range in ms, always frame-aligned and at least [TrimRange.MIN_LENGTH_MS] long. */
@Immutable
data class TrimRange(val startMs: Long, val endMs: Long, val durationMs: Long, val frameMs: Double = DEFAULT_FRAME_MS) {
    val lengthMs: Long get() = endMs - startMs
    val startFraction: Float get() = if (durationMs == 0L) 0f else startMs.toFloat() / durationMs
    val endFraction: Float get() = if (durationMs == 0L) 1f else endMs.toFloat() / durationMs

    /** Moves the start handle to [fraction] of the timeline (snapped to a frame boundary). */
    fun withStart(fraction: Float, maxLengthMs: Long? = null): TrimRange {
        val target = snap(fraction * durationMs).coerceIn(0, endMs - minLength())
        val start = maxLengthMs?.let { maxOf(target, endMs - it) } ?: target
        return copy(startMs = start)
    }

    /** Moves the end handle to [fraction] of the timeline (snapped to a frame boundary). */
    fun withEnd(fraction: Float, maxLengthMs: Long? = null): TrimRange {
        val target = snap(fraction * durationMs).coerceIn(startMs + minLength(), durationMs)
        val end = maxLengthMs?.let { minOf(target, startMs + it) } ?: target
        return copy(endMs = end)
    }

    /** Snaps [ms] to the nearest frame start (frame-accurate trims). */
    fun snap(ms: Float): Long = ((ms / frameMs).roundToLong() * frameMs).roundToLong().coerceIn(0, durationMs)

    private fun minLength(): Long = minOf(MIN_LENGTH_MS, durationMs)

    companion object {
        const val MIN_LENGTH_MS = 500L
        const val DEFAULT_FRAME_MS = 1000.0 / 30

        fun full(durationMs: Long, frameRate: Float): TrimRange =
            TrimRange(0, durationMs, durationMs, if (frameRate > 0) 1000.0 / frameRate else DEFAULT_FRAME_MS)
    }
}

/** Pre-send size estimates for the live badge. */
object TrimEstimator {
    /** Animated exports sample at this rate. */
    const val ANIMATION_FPS = 12
    const val GIF_EDGE = 320
    const val WEBP_EDGE = 480

    /** Typical compressed bytes per pixel per frame (measured on camera footage at the edges above). */
    private const val GIF_BYTES_PER_PIXEL = 0.55
    private const val WEBP_BYTES_PER_PIXEL = 0.09

    fun estimate(output: TrimOutput, range: TrimRange, preset: VideoPreset, mute: Boolean, width: Int, height: Int): Long =
        when (output) {
            TrimOutput.VIDEO -> {
                val audio = if (mute) 0 else preset.audioBitrate
                (preset.videoBitrate + audio).toLong() * range.lengthMs / BITS_PER_BYTE_MS
            }
            TrimOutput.GIF -> animated(range, width, height, GIF_EDGE, GIF_BYTES_PER_PIXEL)
            TrimOutput.WEBP -> animated(range, width, height, WEBP_EDGE, WEBP_BYTES_PER_PIXEL)
        }

    fun frameCount(range: TrimRange): Int = maxOf(1, (range.lengthMs * ANIMATION_FPS / MS_PER_S).toInt())

    /** Frame size for an animated export: longest edge [edge], even dimensions. */
    fun animatedSize(width: Int, height: Int, edge: Int): Pair<Int, Int> {
        val scale = minOf(1.0, edge.toDouble() / maxOf(width, height))
        return maxOf(2, (width * scale / 2).toInt() * 2) to maxOf(2, (height * scale / 2).toInt() * 2)
    }

    private fun animated(range: TrimRange, width: Int, height: Int, edge: Int, bpp: Double): Long {
        val (w, h) = animatedSize(width, height, edge)
        return (frameCount(range) * w * h * bpp).toLong()
    }

    private const val BITS_PER_BYTE_MS = 8_000L
    private const val MS_PER_S = 1000L
}

/** Human-readable size for badges in Pure Persian. */
fun formatApproxBytes(bytes: Long): String = when {
    bytes < KB -> "حدود $bytes بایت"
    bytes < MB -> "حدود ${(bytes + KB / 2) / KB} کیلوبایت"
    else -> {
        val tenths = (bytes * TENTHS + MB / 2) / MB
        "حدود ${tenths / TENTHS}.${tenths % TENTHS} مگابایت"
    }
}

private const val KB = 1024L
private const val MB = 1024L * 1024L
private const val TENTHS = 10
