package com.aether.feature.chat.conversation.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.OrbMaterialTokens
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.controls.OrbStyleMath
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Pure swipe-to-reply geometry (Phase 092), unit-tested. */
object SwipeReplyMath {
    /** Fraction of [maxTravel] at which releasing triggers a reply. */
    const val THRESHOLD_FRACTION = 0.5f

    /**
     * Rubber-band resistance: the bubble follows the finger 1:1 at first, then asymptotically approaches
     * [maxTravel] so it never escapes the row. Negative input (wrong direction) is clamped to 0.
     */
    fun resisted(raw: Float, maxTravel: Float): Float {
        if (raw <= 0f || maxTravel <= 0f) return 0f
        return maxTravel * (1f - 1f / (raw / maxTravel + 1f))
    }

    fun crossed(offset: Float, maxTravel: Float): Boolean = offset >= maxTravel * THRESHOLD_FRACTION
}

/**
 * Magnetic spring horizontal swipe-to-reply wrapper. Dragging toward the reading direction's end (right in LTR,
 * left in RTL) stretches a delicate luminous Nishapur turquoise light tether from the edge to a 3D smoked-glass
 * reply orb that blooms into optical crystal with a haptic/acoustic crystal pop on threshold lock. Glow layers
 * are skipped under `ecoMode` and `reducedMotion`.
 */
@Composable
fun SwipeToReply(enabled: Boolean, onReply: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val maxTravel = with(density) { MAX_TRAVEL.toPx() }
    val orbRadiusPx = with(density) { (REPLY_ORB_SIZE / 2).toPx() }
    val orbBaseCenterPx = with(density) { (ORB_START_PAD + REPLY_ORB_SIZE / 2).toPx() }
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val glowEnabled = !eco && !motion.reducedMotion
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }

    val offset = remember { Animatable(0f) }
    val orbPop = remember { Animatable(1f) }
    var armed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val currentOnReply by rememberUpdatedState(onReply)
    val currentHaptics by rememberUpdatedState(haptics)
    val currentSound by rememberUpdatedState(soundEffects)
    val currentMotion by rememberUpdatedState(motion)

    val orbStyle = if (armed) OrbStyle.TurquoiseCrystal else OrbStyle.SmokedGlass
    val orbMaterial = remember(orbStyle, armed, colors) {
        OrbStyleMath.resolve(orbStyle, active = armed, enabled = true, colors = colors)
    }

    Box(
        modifier
            .drawBehind {
                val currentOffset = offset.value
                if (currentOffset > MIN_VISIBLE_OFFSET_PX) {
                    val progress = (currentOffset / (maxTravel * SwipeReplyMath.THRESHOLD_FRACTION)).coerceIn(0f, 1f)
                    drawSwipeTether(
                        offsetPx = currentOffset,
                        progress = progress,
                        armed = armed,
                        rtl = rtl,
                        orbRadiusPx = orbRadiusPx,
                        orbBaseCenterPx = orbBaseCenterPx,
                        causticColor = colors.causticGlow,
                        specularColor = colors.specularHighlight,
                        accentColor = colors.accent,
                        glowEnabled = glowEnabled,
                    )
                }
            }
            .pointerInput(enabled, rtl, maxTravel) {
                if (!enabled) return@pointerInput
                var raw = 0f
                var isArmed = false
                detectHorizontalDragGestures(
                    onDragStart = {
                        raw = 0f
                        isArmed = false
                        armed = false
                    },
                    onDragEnd = {
                        val shouldReply = isArmed
                        isArmed = false
                        armed = false
                        if (shouldReply) currentOnReply()
                        scope.launch { offset.animateTo(0f, currentMotion.swipeSnap()) }
                        scope.launch { orbPop.animateTo(1f, currentMotion.swipeSnap()) }
                    },
                    onDragCancel = {
                        isArmed = false
                        armed = false
                        scope.launch { offset.animateTo(0f, currentMotion.swipeSnap()) }
                        scope.launch { orbPop.animateTo(1f, currentMotion.swipeSnap()) }
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        raw += if (rtl) -dragAmount else dragAmount
                        if (raw > 0f) change.consume()
                        val next = SwipeReplyMath.resisted(raw, maxTravel)
                        val crossed = SwipeReplyMath.crossed(next, maxTravel)
                        if (crossed && !isArmed) {
                            isArmed = true
                            armed = true
                            currentHaptics.onSwipeReplyThreshold()
                            currentSound.play(TactileSound.CrystalPop)
                            if (!currentMotion.reducedMotion) {
                                scope.launch {
                                    orbPop.snapTo(LOCK_POP_PEAK)
                                    orbPop.animateTo(LOCK_REST_SCALE, currentMotion.orbBloom())
                                }
                            }
                        } else if (!crossed && isArmed) {
                            isArmed = false
                            armed = false
                            scope.launch { orbPop.animateTo(1f, currentMotion.swipeSnap()) }
                        }
                        scope.launch { offset.snapTo(next) }
                    },
                )
            },
    ) {
        val currentOffset = offset.value
        val progress = (currentOffset / (maxTravel * SwipeReplyMath.THRESHOLD_FRACTION)).coerceIn(0f, 1f)
        val orbTravelDelta = (currentOffset * ORB_TRAVEL_RATIO - orbBaseCenterPx).coerceAtLeast(0f)
        val direction = if (rtl) -1f else 1f
        SwipeReplyOrb(
            progress = progress,
            popScale = orbPop.value,
            translationX = direction * orbTravelDelta,
            material = orbMaterial,
            light = light,
            eco = eco,
            highContrastBorder = highContrastBorder,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        Box(Modifier.offset { IntOffset(((if (rtl) -1 else 1) * offset.value).roundToInt(), 0) }) { content() }
    }
}

@Composable
private fun SwipeReplyOrb(
    progress: Float,
    popScale: Float,
    translationX: Float,
    material: OrbMaterialTokens,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .padding(start = ORB_START_PAD)
            .size(REPLY_ORB_SIZE)
            .graphicsLayer {
                alpha = progress
                val baseScale = ORB_MIN_SCALE + (1f - ORB_MIN_SCALE) * progress
                scaleX = baseScale * popScale
                scaleY = baseScale * popScale
                this.translationX = translationX
            }
            .swipeReplyOrbSurface(
                material = material,
                light = light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = AetherIcons.vector(AetherIcon.Reply, AetherIconSize.Compact),
            contentDescription = null,
            tint = material.contentColor,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun DrawScope.drawSwipeTether(
    offsetPx: Float,
    progress: Float,
    armed: Boolean,
    rtl: Boolean,
    orbRadiusPx: Float,
    orbBaseCenterPx: Float,
    causticColor: Color,
    specularColor: Color,
    accentColor: Color,
    glowEnabled: Boolean,
) {
    val startX = if (rtl) size.width else 0f
    val direction = if (rtl) -1f else 1f
    val orbCenterDist = (offsetPx * ORB_TRAVEL_RATIO).coerceAtLeast(orbBaseCenterPx)
    val orbCenterX = (startX + direction * orbCenterDist)
        .coerceIn(orbRadiusPx, (size.width - orbRadiusPx).coerceAtLeast(orbRadiusPx))
    val centerY = size.height / 2f
    val startPoint = Offset(startX, centerY)
    val orbPoint = Offset(orbCenterX, centerY)

    if (!glowEnabled) {
        drawLine(
            color = accentColor.copy(alpha = 0.52f * progress),
            start = startPoint,
            end = orbPoint,
            strokeWidth = 1.5.dp.toPx(),
            cap = StrokeCap.Round,
        )
        return
    }

    val haloRadius = orbRadiusPx * if (armed) ARMED_HALO_SCALE else IDLE_HALO_SCALE
    val haloAlpha = (if (armed) ARMED_HALO_ALPHA else IDLE_HALO_ALPHA) * progress
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to causticColor.copy(alpha = haloAlpha),
            0.55f to causticColor.copy(alpha = haloAlpha * 0.28f),
            1.0f to Color.Transparent,
            center = orbPoint,
            radius = haloRadius.coerceAtLeast(1f),
        ),
        radius = haloRadius,
        center = orbPoint,
    )

    val glowRibbonAlpha = (if (armed) ARMED_GLOW_ALPHA else IDLE_GLOW_ALPHA) * progress
    val glowBrush = Brush.linearGradient(
        0.0f to causticColor.copy(alpha = 0f),
        0.65f to causticColor.copy(alpha = glowRibbonAlpha * 0.72f),
        1.0f to causticColor.copy(alpha = glowRibbonAlpha),
        start = startPoint,
        end = orbPoint,
    )
    drawLine(
        brush = glowBrush,
        start = startPoint,
        end = orbPoint,
        strokeWidth = (5.5.dp * (0.45f + 0.55f * progress)).toPx(),
        cap = StrokeCap.Round,
    )

    val coreEndColor = lerp(causticColor, specularColor, if (armed) 0.48f else 0.18f)
    val coreBrush = Brush.linearGradient(
        0.0f to causticColor.copy(alpha = 0.14f * progress),
        0.55f to causticColor.copy(alpha = 0.72f * progress),
        1.0f to coreEndColor.copy(alpha = (if (armed) 0.94f else 0.76f) * progress),
        start = startPoint,
        end = orbPoint,
    )
    drawLine(
        brush = coreBrush,
        start = startPoint,
        end = orbPoint,
        strokeWidth = (1.6.dp + 0.75.dp * progress).toPx(),
        cap = StrokeCap.Round,
    )
}

private fun Modifier.swipeReplyOrbSurface(
    material: OrbMaterialTokens,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
): Modifier = drawWithCache {
    val radius = (size.minDimension / 2f).coerceAtLeast(1f)
    val center = Offset(size.width / 2f, size.height / 2f)
    val lightFocus = Offset(
        x = center.x + radius * (light.tiltX.coerceIn(-1f, 1f) * 0.34f - 0.14f),
        y = center.y + radius * (light.tiltY.coerceIn(-1f, 1f) * 0.34f - 0.22f),
    )
    val sphereBrush = Brush.radialGradient(
        0.0f to material.domeHighlight,
        0.54f to material.bodyMid,
        1.0f to material.bodyDeep,
        center = lightFocus,
        radius = radius * 1.48f,
    )
    val rimBrush = Brush.linearGradient(
        0.0f to material.rimHighlight.copy(alpha = if (eco) 0.42f else 0.66f),
        0.48f to material.rimHighlight.copy(alpha = 0.16f),
        1.0f to Color.Black.copy(alpha = 0.32f),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val topArcBrush = if (eco) {
        null
    } else {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.34f),
            0.55f to Color.White.copy(alpha = 0.06f),
            1.0f to Color.Transparent,
            startY = center.y - radius * 0.92f,
            endY = center.y + radius * 0.04f,
        )
    }
    val rimStroke = Stroke(width = 1.dp.toPx())
    val hcStroke = Stroke(width = 1.5.dp.toPx())
    val arcTopLeft = Offset(center.x - radius * 0.66f, center.y - radius * 0.88f)
    val arcSize = Size(radius * 1.32f, radius * 0.72f)
    onDrawBehind {
        drawCircle(brush = sphereBrush, radius = radius, center = center)
        if (topArcBrush != null) {
            drawOval(brush = topArcBrush, topLeft = arcTopLeft, size = arcSize)
        }
        drawCircle(brush = rimBrush, radius = (radius - rimStroke.width / 2f).coerceAtLeast(1f), center = center, style = rimStroke)
        if (highContrastBorder != null) {
            drawCircle(
                color = highContrastBorder,
                radius = (radius - hcStroke.width / 2f).coerceAtLeast(1f),
                center = center,
                style = hcStroke,
            )
        }
    }
}

private val MAX_TRAVEL = 112.dp
private val REPLY_ORB_SIZE = 36.dp
private val ORB_START_PAD = 8.dp
private const val ORB_TRAVEL_RATIO = 0.54f
private const val ORB_MIN_SCALE = 0.56f
private const val LOCK_POP_PEAK = 1.24f
private const val LOCK_REST_SCALE = 1.06f
private const val MIN_VISIBLE_OFFSET_PX = 0.5f
private const val ARMED_HALO_SCALE = 2.25f
private const val IDLE_HALO_SCALE = 1.65f
private const val ARMED_HALO_ALPHA = 0.42f
private const val IDLE_HALO_ALPHA = 0.20f
private const val ARMED_GLOW_ALPHA = 0.44f
private const val IDLE_GLOW_ALPHA = 0.24f
