package com.aether.core.media.camera

import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Pure camera-control math, unit-tested on the JVM. */
object CameraMath {
    /** Maps a slider value in [-1, 1] to an exposure-compensation index within [min, max] (0 stays 0). */
    fun exposureIndex(slider: Float, min: Int, max: Int): Int {
        val s = slider.coerceIn(-1f, 1f)
        val raw = if (s >= 0) s * max else -s * min
        return raw.roundToInt().coerceIn(min, max)
    }

    /** Inverse of [exposureIndex] for showing the current index on the slider. */
    fun exposureSlider(index: Int, min: Int, max: Int): Float = when {
        index > 0 && max > 0 -> index.toFloat() / max
        index < 0 && min < 0 -> -(index.toFloat() / min)
        else -> 0f
    }

    /** Applies a pinch [scale] factor to the current zoom ratio, clamped to the camera's range. */
    fun pinchZoom(current: Float, scale: Float, min: Float, max: Float): Float = (current * scale).coerceIn(min, max)

    /** Exposure value step label, e.g. "+0.7 EV", for [index] × [step] (step = numerator/denominator). */
    fun evLabel(index: Int, stepNumerator: Int, stepDenominator: Int): String {
        val ev = if (stepDenominator == 0) 0f else index * stepNumerator.toFloat() / stepDenominator
        val tenths = (ev * TENTHS).roundToInt()
        val sign = if (tenths > 0) "+" else if (tenths < 0) "−" else "±"
        val abs = kotlin.math.abs(tenths)
        return "$sign${abs / TENTHS}.${abs % TENTHS} EV"
    }

    private const val TENTHS = 10
}

/** A capture waiting in the multi-shot carousel. */
@Immutable
data class CapturedShot(val uri: Uri, val isVideo: Boolean, val durationMs: Long = 0)

/** Multi-shot review carousel: up to [MAX_SHOTS] captures (an album, Phase 136), one selected for preview. */
@Immutable
data class ShotCarousel(val shots: ImmutableList<CapturedShot> = persistentListOf(), val selected: Int = -1) {
    val isFull: Boolean get() = shots.size >= MAX_SHOTS
    val current: CapturedShot? get() = shots.getOrNull(selected)

    fun add(shot: CapturedShot): ShotCarousel =
        if (isFull) this else ShotCarousel((shots + shot).toImmutableList(), shots.size)

    fun remove(index: Int): ShotCarousel {
        if (index !in shots.indices) return this
        val next = shots.filterIndexed { i, _ -> i != index }.toImmutableList()
        val sel = when {
            next.isEmpty() -> -1
            selected > index -> selected - 1
            else -> selected.coerceAtMost(next.lastIndex)
        }
        return ShotCarousel(next, sel)
    }

    fun select(index: Int): ShotCarousel = if (index in shots.indices) copy(selected = index) else this

    /** Swaps a capture for its edited version, keeping its place and the selection. */
    fun replace(index: Int, shot: CapturedShot): ShotCarousel =
        if (index in shots.indices) copy(shots = shots.mapIndexed { i, s -> if (i == index) shot else s }.toImmutableList()) else this

    companion object {
        const val MAX_SHOTS = 10
    }
}
