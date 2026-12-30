package com.aether.core.designsystem.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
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
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.roundToInt

private val SliderHeight = 36.dp
private val TrackHeight = 8.dp
private val BaseKnobRadius = 12.dp
private const val ActiveKnobScale = 1.12f

/** Pure math for [AetherCrystalSlider]: range mapping, step quantization, RTL touch mapping, and haptic detents. */
object CrystalSliderMath {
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

    /** Quantized detent bucket index so drags trigger crisp mechanical watch-crown clicks at regular thresholds. */
    fun detentBucket(fraction: Float, steps: Int): Int {
        val buckets = if (steps > 0) steps + 1 else CONTINUOUS_DETENT_BUCKETS
        return (fraction.coerceIn(0f, 1f) * buckets).roundToInt()
    }
}

/**
 * Tactile 3D optical-crystal slider: a recessed dark ceramic groove with luminous Nishapur turquoise fill,
 * optional brushed-gold step indices, a sculpted 3D brushed champagne-gold spherical knob, and crisp mechanical
 * haptic detents on threshold crossings.
 */
@Composable
fun AetherCrystalSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val thumbRadiusPx = with(LocalDensity.current) { BaseKnobRadius.toPx() }

    val currentRange by rememberUpdatedState(valueRange)
    val currentSteps by rememberUpdatedState(steps)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)
    val currentHaptics by rememberUpdatedState(haptics)
    val currentSound by rememberUpdatedState(soundEffects)

    var dragging by remember { mutableStateOf(false) }
    var lastBucket by remember { mutableIntStateOf(-1) }
    val knobScale by animateFloatAsState(
        targetValue = if (dragging && enabled) ActiveKnobScale else 1f,
        animationSpec = motion.tactilePress(),
        label = "crystalSliderKnobScale",
    )

    val fraction = CrystalSliderMath.valueToFraction(value, valueRange)

    fun dispatchPosition(x: Float, width: Float, forceDetent: Boolean) {
        val nextFraction = CrystalSliderMath.fractionForX(x, width, thumbRadiusPx, rtl)
        val nextBucket = CrystalSliderMath.detentBucket(nextFraction, currentSteps)
        if (forceDetent || nextBucket != lastBucket) {
            lastBucket = nextBucket
            currentHaptics.onMechanicalDetent()
            currentSound.play(TactileSound.DetentTick)
        }
        currentOnChange(CrystalSliderMath.fractionToValue(nextFraction, currentRange, currentSteps))
    }

    Canvas(
        modifier = modifier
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
                        val nextFrac = CrystalSliderMath.valueToFraction(target, currentRange)
                        val snapped = CrystalSliderMath.fractionToValue(nextFrac, currentRange, currentSteps)
                        currentHaptics.onMechanicalDetent()
                        currentOnChange(snapped)
                        currentOnFinished?.invoke()
                        true
                    }
                }
            }
            .sliderGestures(
                enabled = enabled,
                rtl = rtl,
                thumbRadiusPx = thumbRadiusPx,
                onDragStateChange = { active ->
                    dragging = active
                    if (!active) lastBucket = -1
                },
                onPosition = { x, width, forceDetent -> dispatchPosition(x, width, forceDetent) },
                onFinished = { currentOnFinished?.invoke() },
            ),
    ) {
        val baseRadius = BaseKnobRadius.toPx()
        val trackH = TrackHeight.toPx()
        val trackLeft = baseRadius
        val trackRight = (size.width - baseRadius).coerceAtLeast(trackLeft + 1f)
        val trackWidth = trackRight - trackLeft
        val centerY = size.height / 2f
        val visualFraction = if (rtl) 1f - fraction else fraction
        val thumbX = trackLeft + trackWidth * visualFraction

        drawSliderGroove(colors, trackLeft, trackWidth, trackH, centerY, steps, highContrast)
        drawSliderFill(colors, trackLeft, trackRight, trackH, centerY, thumbX, rtl, enabled, eco)
        drawGoldKnob(colors, Offset(thumbX, centerY), baseRadius * knobScale, light, enabled, eco, highContrast)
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

private fun DrawScope.drawSliderGroove(
    colors: AetherColorScheme,
    trackLeft: Float,
    trackWidth: Float,
    trackHeight: Float,
    centerY: Float,
    steps: Int,
    highContrast: Boolean,
) {
    val top = centerY - trackHeight / 2f
    val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)
    val grooveTop = if (colors.isDark) {
        lerp(colors.canvas, colors.ceramicBevelShadow, 0.6f)
    } else {
        lerp(colors.hairline, colors.ceramicBevelShadow, 0.25f)
    }
    val grooveBase = if (colors.isDark) colors.surface else lerp(colors.surface, colors.hairline, 0.45f)
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.0f to grooveTop,
            0.55f to grooveBase,
            1.0f to lerp(grooveBase, colors.ceramicBevelLight, 0.25f),
            startY = top,
            endY = top + trackHeight,
        ),
        topLeft = Offset(trackLeft, top),
        size = Size(trackWidth, trackHeight),
        cornerRadius = corner,
    )
    drawRoundRect(
        color = if (highContrast) colors.ink else colors.hairline.copy(alpha = 0.7f),
        topLeft = Offset(trackLeft, top),
        size = Size(trackWidth, trackHeight),
        cornerRadius = corner,
        style = Stroke(width = 0.75.dp.toPx()),
    )
    if (steps > 0) {
        val intervals = steps + 1
        val dotRadius = 1.25.dp.toPx()
        for (i in 1 until intervals) {
            val tickX = trackLeft + trackWidth * (i.toFloat() / intervals)
            drawCircle(
                color = colors.specularHighlight.copy(alpha = 0.36f),
                radius = dotRadius,
                center = Offset(tickX, centerY),
            )
        }
    }
}

private fun DrawScope.drawSliderFill(
    colors: AetherColorScheme,
    trackLeft: Float,
    trackRight: Float,
    trackHeight: Float,
    centerY: Float,
    thumbX: Float,
    rtl: Boolean,
    enabled: Boolean,
    eco: Boolean,
) {
    val fillStart = if (rtl) thumbX else trackLeft
    val fillEnd = if (rtl) trackRight else thumbX
    val fillWidth = (fillEnd - fillStart).coerceAtLeast(0f)
    if (fillWidth <= 0.5f) return

    val top = centerY - trackHeight / 2f
    val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

    // Subtle under-groove turquoise caustic halo.
    if (!eco && enabled) {
        val haloHeight = trackHeight * 2.4f
        drawRoundRect(
            brush = Brush.verticalGradient(
                0.0f to Color.Transparent,
                0.5f to colors.causticGlow.copy(alpha = 0.24f),
                1.0f to Color.Transparent,
                startY = centerY - haloHeight / 2f,
                endY = centerY + haloHeight / 2f,
            ),
            topLeft = Offset(fillStart, centerY - haloHeight / 2f),
            size = Size(fillWidth, haloHeight),
            cornerRadius = CornerRadius(haloHeight / 2f, haloHeight / 2f),
        )
    }

    val startC = if (enabled) colors.outgoingBubbleStart else colors.inkTertiary.copy(alpha = 0.45f)
    val endC = if (enabled) colors.causticGlow else colors.inkTertiary.copy(alpha = 0.55f)
    val gradientColors = if (rtl) listOf(endC, startC) else listOf(startC, endC)
    drawRoundRect(
        brush = Brush.horizontalGradient(colors = gradientColors, startX = fillStart, endX = fillEnd),
        topLeft = Offset(fillStart, top),
        size = Size(fillWidth, trackHeight),
        cornerRadius = corner,
    )
    if (!eco && enabled) {
        drawRoundRect(
            brush = Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.30f),
                1.0f to Color.Transparent,
                startY = top,
                endY = top + trackHeight * 0.55f,
            ),
            topLeft = Offset(fillStart, top),
            size = Size(fillWidth, trackHeight * 0.55f),
            cornerRadius = corner,
        )
    }
}

private fun DrawScope.drawGoldKnob(
    colors: AetherColorScheme,
    center: Offset,
    radius: Float,
    light: SpatialLightState,
    enabled: Boolean,
    eco: Boolean,
    highContrast: Boolean,
) {
    val gold = if (enabled) colors.specularHighlight else colors.inkTertiary
    val bronzeShadow = if (enabled) lerp(gold, Color(0xFF3E2E14), 0.48f) else colors.surface
    val highlight = if (enabled) lerp(gold, Color.White, 0.42f) else colors.surfaceElevated

    if (!eco && enabled) {
        val auraRadius = radius * 1.55f
        val shadowCenter = Offset(center.x, center.y + 2.dp.toPx())
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to gold.copy(alpha = 0.28f),
                0.55f to Color.Black.copy(alpha = 0.22f),
                1.0f to Color.Transparent,
                center = shadowCenter,
                radius = auraRadius,
            ),
            radius = auraRadius,
            center = shadowCenter,
        )
    }

    val focus = Offset(
        x = center.x + radius * (light.tiltX.coerceIn(-1f, 1f) * 0.30f - 0.16f),
        y = center.y + radius * (light.tiltY.coerceIn(-1f, 1f) * 0.30f - 0.22f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to highlight,
            0.52f to gold,
            1.0f to bronzeShadow,
            center = focus,
            radius = radius * 1.45f,
        ),
        radius = radius,
        center = center,
    )

    // Delicate convex optical-glass specular cap on upper dome.
    if (!eco && enabled) {
        val capWidth = radius * 1.24f
        val capHeight = radius * 0.64f
        drawOval(
            brush = Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.46f),
                1.0f to Color.Transparent,
                startY = center.y - radius * 0.86f,
                endY = center.y - radius * 0.10f,
            ),
            topLeft = Offset(center.x - capWidth / 2f, center.y - radius * 0.86f),
            size = Size(capWidth, capHeight),
        )
    }

    // Watch-crown concentric metallic micro-bevel ring.
    drawCircle(
        color = Color.White.copy(alpha = if (enabled) 0.26f else 0.10f),
        radius = radius * 0.38f,
        center = center,
        style = Stroke(width = 0.65.dp.toPx()),
    )

    val rimColor = if (highContrast) colors.ink else highlight.copy(alpha = 0.78f)
    drawCircle(
        color = rimColor,
        radius = (radius - 0.5.dp.toPx()).coerceAtLeast(1f),
        center = center,
        style = Stroke(width = if (highContrast) 1.5.dp.toPx() else 0.85.dp.toPx()),
    )
}
