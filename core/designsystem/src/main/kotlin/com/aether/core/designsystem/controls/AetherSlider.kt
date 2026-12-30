package com.aether.core.designsystem.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.StudioLight
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.roundToInt

/** Pure math for [AetherSlider]: range mapping, step quantization, RTL touch mapping, and haptic detents. */
object SliderMath {
    private const val CONTINUOUS_DETENT_BUCKETS = 12

    /** Maps [value] into `[0f, 1f]` within [valueRange]. */
    fun valueToFraction(value: Float, valueRange: ClosedFloatingPointRange<Float>): Float {
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f || value.isNaN()) return 0f
        return ((value - valueRange.start) / span).coerceIn(0f, 1f)
    }

    /** Maps a normalized `[0f, 1f]` fraction back into [valueRange], snapping to [steps] discrete stops when `steps > 0`. */
    fun fractionToValue(fraction: Float, valueRange: ClosedFloatingPointRange<Float>, steps: Int = 0): Float {
        val clamped = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        val snapped = if (steps > 0) {
            val intervals = steps + 1
            (clamped * intervals).roundToInt().toFloat() / intervals
        } else {
            clamped
        }
        return valueRange.start + snapped * (valueRange.endInclusive - valueRange.start)
    }

    /** Converts horizontal pointer coordinate [x] inside [width] into a `[0f, 1f]` fraction (RTL-aware). */
    fun fractionForX(x: Float, width: Float, thumbRadiusPx: Float, rtl: Boolean): Float {
        val usable = (width - thumbRadiusPx * 2f).coerceAtLeast(1f)
        val raw = ((x - thumbRadiusPx) / usable).coerceIn(0f, 1f)
        return if (rtl) 1f - raw else raw
    }

    /** Quantized detent bucket index so drags trigger crisp clicks at regular thresholds. */
    fun detentBucket(fraction: Float, steps: Int): Int {
        val buckets = if (steps > 0) steps + 1 else CONTINUOUS_DETENT_BUCKETS
        return (fraction.coerceIn(0f, 1f) * buckets).roundToInt()
    }
}

/**
 * A bead in a groove. Your own matter fills the groove behind it, the bead swells while it is held, and it trails the
 * finger like a drop, longer the faster it is pulled.
 */
@Composable
fun AetherSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val motion = AetherTheme.motion
    val light = rememberStudioLight()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val beadRadius = with(LocalDensity.current) { BeadRadius.toPx() }

    val currentRange by rememberUpdatedState(valueRange)
    val currentSteps by rememberUpdatedState(steps)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)
    val currentHaptics by rememberUpdatedState(AetherTheme.haptics)
    val currentSound by rememberUpdatedState(AetherTheme.soundEffects)

    var dragging by remember { mutableStateOf(false) }
    var lastBucket by remember { mutableIntStateOf(-1) }
    val swell by animateFloatAsState(if (dragging && enabled) HeldScale else 1f, motion.orbBloom(), label = "sliderSwell")
    val fraction = SliderMath.valueToFraction(value, valueRange)
    val head by animateFloatAsState(fraction, motion.tactilePress(), label = "sliderHead")
    val tail by animateFloatAsState(fraction, motion.swipeSnap(), label = "sliderTail")

    fun dispatchPosition(x: Float, width: Float, forceDetent: Boolean) {
        val nextFraction = SliderMath.fractionForX(x, width, beadRadius, rtl)
        val nextBucket = SliderMath.detentBucket(nextFraction, currentSteps)
        if (forceDetent || nextBucket != lastBucket) {
            lastBucket = nextBucket
            currentHaptics.perform(HapticEvent.Detent)
            currentSound.play(TactileSound.Detent)
        }
        currentOnChange(SliderMath.fractionToValue(nextFraction, currentRange, currentSteps))
    }

    Spacer(
        modifier
            .fillMaxWidth()
            .height(SliderHeight)
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = value.coerceIn(valueRange),
                    range = valueRange,
                    steps = steps,
                )
                if (!enabled) {
                    disabled()
                } else {
                    setProgress { target ->
                        val nextFraction = SliderMath.valueToFraction(target, currentRange)
                        currentHaptics.perform(HapticEvent.Detent)
                        currentOnChange(SliderMath.fractionToValue(nextFraction, currentRange, currentSteps))
                        currentOnFinished?.invoke()
                        true
                    }
                }
            }
            .sliderGestures(
                enabled = enabled,
                rtl = rtl,
                thumbRadiusPx = beadRadius,
                onDragStateChange = { active ->
                    dragging = active
                    if (!active) lastBucket = -1
                },
                onPosition = { x, width, forceDetent -> dispatchPosition(x, width, forceDetent) },
                onFinished = { currentOnFinished?.invoke() },
            )
            .drawBehind {
                val groove = GrooveHeight.toPx()
                val fill = groove - 4.dp.toPx()
                val middle = size.height / 2f
                val travel = (size.width - beadRadius * 2f).coerceAtLeast(1f)
                val radius = beadRadius * swell
                val from = beadRadius + travel * minOf(head, tail)
                val to = beadRadius + travel * maxOf(head, tail)
                val inset = beadRadius - groove / 2f
                span(matter.well, light, inset, size.width - inset, middle, groove)
                if (steps > 0) notches(steps, beadRadius, travel, middle, colors.inkTertiary)
                val filled = if (enabled) matter.mine else matter.dormant
                span(filled, light, inset + 2.dp.toPx(), beadRadius + travel * head, middle, fill)
                span(if (enabled) matter.control else matter.dormant, light, from - radius, to + radius, middle, radius * 2f)
            },
    )
}

/** Draws a capsule between two distances from the leading edge. */
private fun DrawScope.span(matter: Matter, light: StudioLight, from: Float, to: Float, middle: Float, thickness: Float) {
    val width = to - from
    if (width < thickness * 0.5f) return
    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - to else from
    with(MatterRenderer) { body(matter, MatterShape.Capsule, light, Offset(left, middle - thickness / 2f), Size(width, thickness)) }
}

private fun DrawScope.notches(steps: Int, start: Float, travel: Float, middle: Float, color: Color) {
    for (i in 1..steps) {
        val at = start + travel * i / (steps + 1)
        drawCircle(color, 1.5.dp.toPx(), Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - at else at, middle))
    }
}

private fun Modifier.sliderGestures(
    enabled: Boolean,
    rtl: Boolean,
    thumbRadiusPx: Float,
    onDragStateChange: (Boolean) -> Unit,
    onPosition: (x: Float, width: Float, forceDetent: Boolean) -> Unit,
    onFinished: () -> Unit,
): Modifier {
    if (!enabled) return this
    return this
        .pointerInput(rtl, thumbRadiusPx) {
            detectTapGestures { offset ->
                onPosition(offset.x, size.width.toFloat(), true)
                onFinished()
            }
        }
        .pointerInput(rtl, thumbRadiusPx) {
            detectHorizontalDragGestures(
                onDragStart = { start ->
                    onDragStateChange(true)
                    onPosition(start.x, size.width.toFloat(), true)
                },
                onDragEnd = {
                    onDragStateChange(false)
                    onFinished()
                },
                onDragCancel = { onDragStateChange(false) },
            ) { change, _ ->
                change.consume()
                onPosition(change.position.x, size.width.toFloat(), false)
            }
        }
}

private val SliderHeight = 44.dp
private val GrooveHeight = 14.dp
private val BeadRadius = 15.dp
private const val HeldScale = 1.18f
