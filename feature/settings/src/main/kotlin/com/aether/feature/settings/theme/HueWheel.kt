package com.aether.feature.settings.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pure geometry of the hue wheel (0° at the top, clockwise), unit-tested. */
object HueMath {
    const val FULL_TURN = 360f

    /** Hue for a touch at offset ([dx], [dy]) from the wheel centre. */
    fun hueAt(dx: Float, dy: Float): Float {
        val degrees = Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())).toFloat()
        return normalize(degrees)
    }

    fun normalize(hue: Float): Float = ((hue % FULL_TURN) + FULL_TURN) % FULL_TURN

    /** Offset of the thumb for [hue] on a ring of [radius]. */
    fun thumbOffset(hue: Float, radius: Float): Offset {
        val radians = hue / FULL_TURN * 2 * PI
        return Offset((radius * sin(radians)).toFloat(), (-radius * cos(radians)).toFloat())
    }

    /** Rounds to whole degrees and wraps 360 → 0, so TalkBack adjustments land on clean values. */
    fun snap(hue: Float): Float = normalize(hue.roundToInt().toFloat())
}

private val HueStops = List(7) { Color.hsv(it * 60f % HueMath.FULL_TURN, 0.75f, 0.95f) }
private val GoldBronzeShadow = Color(0xFF4A371A)
private const val DETENT_DEGREES = 15f

/**
 * Circular accent-hue picker set inside a smoked-glass bezel with a sculpted 3D brushed champagne-gold
 * indicator bead. Tap or drag anywhere on the ring; TalkBack users adjust it like a slider (`setProgress`)
 * and hear the current hue as the state description.
 */
@Composable
fun HueWheel(
    hue: Float?,
    onHueChange: (Float) -> Unit,
    onHueChangeFinished: () -> Unit,
    label: String,
    valueDescription: String,
    modifier: Modifier = Modifier,
    diameter: Dp = 200.dp,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects

    val latestChange by rememberUpdatedState(onHueChange)
    val latestFinish by rememberUpdatedState(onHueChangeFinished)
    val latestHaptics by rememberUpdatedState(haptics)
    val latestSound by rememberUpdatedState(soundEffects)
    var lastBucket by remember { mutableIntStateOf(-1) }

    val ring = 22.dp
    val thumbFill = hue?.let { Color.hsv(it, 0.75f, 0.95f) } ?: colors.accent

    Box(
        modifier
            .size(diameter)
            .semantics {
                contentDescription = label
                stateDescription = valueDescription
                progressBarRangeInfo = ProgressBarRangeInfo(hue ?: 0f, 0f..HueMath.FULL_TURN)
                setProgress { target ->
                    latestHaptics.perform(HapticEvent.Detent)
                    latestChange(HueMath.snap(target))
                    latestFinish()
                    true
                }
            }
            .hueWheelGestures(
                onTapHue = { nextHue ->
                    latestHaptics.perform(HapticEvent.Detent)
                    latestSound.play(TactileSound.Detent)
                    latestChange(nextHue)
                    latestFinish()
                },
                onDragStart = { lastBucket = -1 },
                onDragHue = { nextHue ->
                    val bucket = (nextHue / DETENT_DEGREES).toInt()
                    if (bucket != lastBucket) {
                        lastBucket = bucket
                        latestHaptics.perform(HapticEvent.Detent)
                    }
                    latestChange(nextHue)
                },
                onDragEnd = {
                    lastBucket = -1
                    latestFinish()
                },
                onDragCancel = { lastBucket = -1 },
            ),
    ) {
        Canvas(Modifier.size(diameter)) {
            val strokePx = ring.toPx()
            val outerBezelPadding = 6.dp.toPx()
            val outerRadius = (size.minDimension / 2f - 1.dp.toPx()).coerceAtLeast(1f)
            val ringRadius = (outerRadius - outerBezelPadding - strokePx / 2f).coerceAtLeast(1f)

            drawSmokedGlassBezel(colors, outerRadius, ringRadius, strokePx, light, eco, highContrast)

            // sweepGradient starts at 3 o'clock; rotate so 0° sits at 12 o'clock like the picker math.
            rotateQuarter {
                drawCircle(Brush.sweepGradient(HueStops, center), radius = ringRadius, style = Stroke(strokePx))
            }

            // Crisp metallic inner & outer chamfers framing the spectrum channel.
            drawCircle(
                color = colors.inkTertiary.copy(alpha = 0.28f),
                radius = ringRadius + strokePx / 2f,
                center = center,
                style = Stroke(width = 0.85.dp.toPx()),
            )
            drawCircle(
                color = Color.Black.copy(alpha = if (colors.isDark) 0.42f else 0.16f),
                radius = (ringRadius - strokePx / 2f).coerceAtLeast(1f),
                center = center,
                style = Stroke(width = 0.9.dp.toPx()),
            )

            drawCenterGemMedallion(thumbFill, ringRadius * 0.46f, colors, light, eco)

            if (hue != null) {
                val thumbCenter = center + HueMath.thumbOffset(hue, ringRadius)
                drawGoldIndicatorBead(thumbCenter, strokePx * 0.66f, thumbFill, colors, light, eco, highContrast)
            }
        }
    }
}

private fun Modifier.hueWheelGestures(
    onTapHue: (Float) -> Unit,
    onDragStart: () -> Unit,
    onDragHue: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
): Modifier = this
    .pointerInput(Unit) {
        detectTapGestures { pos ->
            onTapHue(HueMath.hueAt(pos.x - size.width / 2f, pos.y - size.height / 2f))
        }
    }
    .pointerInput(Unit) {
        detectDragGestures(
            onDragStart = { onDragStart() },
            onDragEnd = onDragEnd,
            onDragCancel = onDragCancel,
        ) { change, _ ->
            onDragHue(HueMath.hueAt(change.position.x - size.width / 2f, change.position.y - size.height / 2f))
        }
    }

private fun DrawScope.drawSmokedGlassBezel(
    colors: AetherColorScheme,
    outerRadius: Float,
    ringRadius: Float,
    strokePx: Float,
    light: SpatialLightState,
    eco: Boolean,
    highContrast: Boolean,
) {
    val trayTop = lerp(colors.surfaceElevated, colors.canvas, 0.24f)
    val trayDeep = lerp(colors.canvas, colors.surface, 0.42f)
    val focus = Offset(
        x = center.x + outerRadius * (light.tiltX.coerceIn(-1f, 1f) * 0.26f - 0.14f),
        y = center.y + outerRadius * (light.tiltY.coerceIn(-1f, 1f) * 0.26f - 0.18f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to trayTop,
            0.70f to colors.surface,
            1.0f to trayDeep,
            center = focus,
            radius = outerRadius * 1.45f,
        ),
        radius = outerRadius,
        center = center,
    )
    // Recessed channel backing behind the hue ring.
    drawCircle(
        color = colors.canvas.copy(alpha = if (colors.isDark) 0.72f else 0.35f),
        radius = ringRadius,
        center = center,
        style = Stroke(width = strokePx + 3.dp.toPx()),
    )
    val bezelRim = if (highContrast) {
        Brush.linearGradient(listOf(colors.ink, colors.ink))
    } else {
        Brush.linearGradient(
            0.0f to colors.inkTertiary.copy(alpha = if (eco) 0.34f else 0.60f),
            0.52f to colors.hairline.copy(alpha = 0.45f),
            1.0f to Color.Black.copy(alpha = 0.38f),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
    }
    drawCircle(
        brush = bezelRim,
        radius = (outerRadius - 0.6.dp.toPx()).coerceAtLeast(1f),
        center = center,
        style = Stroke(width = if (highContrast) 1.6.dp.toPx() else 1.1.dp.toPx()),
    )
}

private fun DrawScope.drawCenterGemMedallion(
    gemColor: Color,
    radius: Float,
    colors: AetherColorScheme,
    light: SpatialLightState,
    eco: Boolean,
) {
    if (!eco) {
        val auraRadius = radius * 1.42f
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to gemColor.copy(alpha = 0.28f),
                0.60f to gemColor.copy(alpha = 0.08f),
                1.0f to Color.Transparent,
                center = center,
                radius = auraRadius,
            ),
            radius = auraRadius,
            center = center,
        )
    }
    val highlight = lerp(gemColor, Color.White, 0.42f)
    val deep = lerp(gemColor, Color.Black, 0.46f)
    val lightSpot = Offset(
        x = center.x + radius * (light.tiltX.coerceIn(-1f, 1f) * 0.28f - 0.18f),
        y = center.y + radius * (light.tiltY.coerceIn(-1f, 1f) * 0.28f - 0.24f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to highlight,
            0.54f to gemColor,
            1.0f to deep,
            center = lightSpot,
            radius = radius * 1.48f,
        ),
        radius = radius,
        center = center,
    )
    if (!eco) {
        val capW = radius * 1.24f
        val capH = radius * 0.62f
        drawOval(
            brush = Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.36f),
                1.0f to Color.Transparent,
                startY = center.y - radius * 0.88f,
                endY = center.y - radius * 0.10f,
            ),
            topLeft = Offset(center.x - capW / 2f, center.y - radius * 0.88f),
            size = Size(capW, capH),
        )
    }
    drawCircle(
        color = colors.inkTertiary.copy(alpha = 0.72f),
        radius = (radius - 0.5.dp.toPx()).coerceAtLeast(1f),
        center = center,
        style = Stroke(width = 1.2.dp.toPx()),
    )
}

private fun DrawScope.drawGoldIndicatorBead(
    thumbCenter: Offset,
    radius: Float,
    coreColor: Color,
    colors: AetherColorScheme,
    light: SpatialLightState,
    eco: Boolean,
    highContrast: Boolean,
) {
    val gold = colors.inkTertiary
    val goldBright = lerp(gold, Color.White, 0.45f)
    val goldDeep = lerp(gold, GoldBronzeShadow, 0.50f)

    if (!eco) {
        val shadowCenter = Offset(thumbCenter.x, thumbCenter.y + 2.dp.toPx())
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to Color.Black.copy(alpha = 0.42f),
                0.55f to gold.copy(alpha = 0.22f),
                1.0f to Color.Transparent,
                center = shadowCenter,
                radius = radius * 1.55f,
            ),
            radius = radius * 1.55f,
            center = shadowCenter,
        )
    }

    val focus = Offset(
        x = thumbCenter.x + radius * (light.tiltX.coerceIn(-1f, 1f) * 0.26f - 0.18f),
        y = thumbCenter.y + radius * (light.tiltY.coerceIn(-1f, 1f) * 0.26f - 0.22f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to goldBright,
            0.55f to gold,
            1.0f to goldDeep,
            center = focus,
            radius = radius * 1.45f,
        ),
        radius = radius,
        center = thumbCenter,
    )

    val coreRadius = radius * 0.62f
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to lerp(coreColor, Color.White, 0.34f),
            0.65f to coreColor,
            1.0f to lerp(coreColor, Color.Black, 0.30f),
            center = Offset(thumbCenter.x - coreRadius * 0.22f, thumbCenter.y - coreRadius * 0.24f),
            radius = coreRadius * 1.4f,
        ),
        radius = coreRadius,
        center = thumbCenter,
    )

    if (!eco) {
        drawCircle(
            color = Color.White.copy(alpha = 0.72f),
            radius = (coreRadius * 0.24f).coerceAtLeast(1f),
            center = Offset(thumbCenter.x - coreRadius * 0.28f, thumbCenter.y - coreRadius * 0.30f),
        )
    }

    drawCircle(
        color = if (highContrast) colors.ink else goldBright.copy(alpha = 0.85f),
        radius = (radius - 0.5.dp.toPx()).coerceAtLeast(1f),
        center = thumbCenter,
        style = Stroke(width = if (highContrast) 1.6.dp.toPx() else 0.9.dp.toPx()),
    )
}

private inline fun DrawScope.rotateQuarter(block: DrawScope.() -> Unit) {
    drawContext.transform.rotate(-90f, center)
    block()
    drawContext.transform.rotate(90f, center)
}
