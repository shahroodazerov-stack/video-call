package com.aether.core.designsystem.audio

import kotlin.math.exp
import kotlin.math.max

/** Voice-note playback speeds, cycled by the speed pill. */
enum class PlaybackSpeed(val factor: Float, val label: String) {
    Normal(1f, "1×"),
    Fast(1.5f, "1.5×"),
    Double(2f, "2×"),
    ;

    fun next(): PlaybackSpeed = entries[(ordinal + 1) % entries.size]
}

/** Pure waveform geometry shared by the scrubber and recorder, unit-tested on the JVM. */
object WaveformMath {
    /** Shortest visible bar so silence still reads as a waveform. */
    const val MIN_BAR = 0.08f

    /**
     * Downsamples [samples] (any non-negative amplitudes) into [bars] buckets by peak, normalised so the loudest bar
     * is 1. Upsamples by nearest neighbour when there are fewer samples than bars.
     */
    fun resample(samples: List<Float>, bars: Int): FloatArray {
        if (bars <= 0) return FloatArray(0)
        if (samples.isEmpty()) return FloatArray(bars) { MIN_BAR }
        val out = FloatArray(bars)
        for (b in 0 until bars) {
            val from = (b.toLong() * samples.size / bars).toInt()
            val to = max(from + 1, ((b + 1).toLong() * samples.size / bars).toInt()).coerceAtMost(samples.size)
            var peak = 0f
            for (i in from until to) peak = max(peak, samples[i].coerceAtLeast(0f))
            out[b] = peak
        }
        val loudest = out.max()
        for (b in out.indices) out[b] = if (loudest > 0f) (out[b] / loudest).coerceAtLeast(MIN_BAR) else MIN_BAR
        return out
    }

    /** How many bars of [barWidth] separated by [gap] fit in [width]. */
    fun barCount(width: Float, barWidth: Float, gap: Float): Int =
        if (width <= 0f || barWidth <= 0f) 0 else ((width + gap) / (barWidth + gap)).toInt().coerceAtLeast(1)

    /** Playback fraction under a pointer at [x] in a track of [width]; mirrored in RTL so the start is on the right. */
    fun fractionAt(x: Float, width: Float, rtl: Boolean): Float {
        if (width <= 0f) return 0f
        val ltr = (x / width).coerceIn(0f, 1f)
        return if (rtl) 1f - ltr else ltr
    }

    /** The trailing [count] amplitudes of a live recording, left-padded with silence. */
    fun liveWindow(amplitudes: List<Float>, count: Int): FloatArray {
        if (count <= 0) return FloatArray(0)
        val out = FloatArray(count) { MIN_BAR }
        val take = minOf(count, amplitudes.size)
        for (i in 0 until take) {
            out[count - take + i] = amplitudes[amplitudes.size - take + i].coerceIn(MIN_BAR, 1f)
        }
        return out
    }

    /** Swell of a bar [distance] reaches away from a finger: 1 under it, slightly negative beside it, 0 far off. */
    fun swellAt(distance: Float): Float {
        val square = distance * distance
        return (1f - square * TROUGH) * exp(-square)
    }

    private const val TROUGH = 0.7f
}
