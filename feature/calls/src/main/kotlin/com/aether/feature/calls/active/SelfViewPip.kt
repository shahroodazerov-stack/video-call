package com.aether.feature.calls.active

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Resting corner of the self-view card (absolute, not mirrored in RTL: the camera preview is physical). */
enum class PipCorner(val left: Boolean, val top: Boolean) {
    TOP_LEFT(true, true),
    TOP_RIGHT(false, true),
    BOTTOM_LEFT(true, false),
    BOTTOM_RIGHT(false, false),
}

/** Pure geometry of the draggable self-view, unit-tested. All values in pixels. */
object PipSnap {
    /** How far (seconds of travel) a fling projects the card before choosing a corner. */
    const val PROJECTION_SECONDS = 0.18f

    data class Bounds(
        val width: Float,
        val height: Float,
        val cardWidth: Float,
        val cardHeight: Float,
        val margin: Float,
        val top: Float,
        val bottom: Float,
    )

    fun offsetOf(corner: PipCorner, b: Bounds): Offset {
        val x = if (corner.left) b.margin else b.width - b.cardWidth - b.margin
        val y = if (corner.top) b.top + b.margin else b.height - b.bottom - b.cardHeight - b.margin
        return Offset(x, y)
    }

    /** Corner nearest to where the card's centre would land after a fling at [velocity] (px/s). */
    fun nearest(position: Offset, velocity: Offset, b: Bounds): PipCorner {
        val cx = position.x + b.cardWidth / 2 + velocity.x * PROJECTION_SECONDS
        val cy = position.y + b.cardHeight / 2 + velocity.y * PROJECTION_SECONDS
        val left = cx < b.width / 2
        val top = cy < (b.top + b.height - b.bottom) / 2
        return PipCorner.entries.first { it.left == left && it.top == top }
    }
}

/**
 * Floating gold-beveled self-view card: 20dp rounded geometry framed by a precision 1dp brushed champagne-gold
 * hairline bezel, subtle depth shadow, and fling-aware silky spring corner snap. TalkBack users move it with
 * custom actions.
 */
@Composable
fun DraggableSelfView(
    modifier: Modifier = Modifier,
    cardWidth: Dp = 104.dp,
    cardHeight: Dp = 152.dp,
    margin: Dp = 16.dp,
    topReserved: Dp = 92.dp,
    bottomReserved: Dp = 160.dp,
    moveLabel: (PipCorner) -> String,
    content: @Composable () -> Unit,
) {
    var corner by rememberSaveable { mutableStateOf(PipCorner.TOP_LEFT) }
    val density = LocalDensity.current
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val goldBezel = colors.inkTertiary.copy(alpha = GOLD_BEZEL_ALPHA)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val bounds = with(density) {
            PipSnap.Bounds(
                width = constraints.maxWidth.toFloat(),
                height = constraints.maxHeight.toFloat(),
                cardWidth = cardWidth.toPx(),
                cardHeight = cardHeight.toPx(),
                margin = margin.toPx(),
                top = topReserved.toPx(),
                bottom = bottomReserved.toPx(),
            )
        }
        val offset = remember { Animatable(PipSnap.offsetOf(corner, bounds), Offset.VectorConverter) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(corner, bounds) { offset.animateTo(PipSnap.offsetOf(corner, bounds), motion.swipeSnap()) }
        Box(
            Modifier
                .offset { IntOffset(offset.value.x.roundToInt(), offset.value.y.roundToInt()) }
                .size(cardWidth, cardHeight)
                .then(
                    if (eco) {
                        Modifier
                    } else {
                        Modifier.shadow(
                            elevation = 18.dp,
                            shape = PipCardShape,
                            ambientColor = Color.Black,
                            spotColor = Color.Black,
                        )
                    },
                )
                .clip(PipCardShape)
                .goldBeveledHairline(cornerRadius = PipCornerRadius, bezelColor = goldBezel, light = light)
                .semantics {
                    customActions = PipCorner.entries.filter { it != corner }.map { target ->
                        CustomAccessibilityAction(moveLabel(target)) {
                            corner = target
                            true
                        }
                    }
                }
                .pointerInput(bounds) {
                    val tracker = VelocityTracker()
                    detectDragGestures(
                        onDragStart = { tracker.resetTracking() },
                        onDragEnd = {
                            val v = tracker.calculateVelocity()
                            val next = PipSnap.nearest(offset.value, Offset(v.x, v.y), bounds)
                            if (next != corner) haptics.perform(HapticEvent.Detent)
                            if (next == corner) {
                                scope.launch { offset.animateTo(PipSnap.offsetOf(next, bounds), motion.swipeSnap()) }
                            }
                            corner = next
                        },
                        onDragCancel = {
                            scope.launch { offset.animateTo(PipSnap.offsetOf(corner, bounds), motion.swipeSnap()) }
                        },
                    ) { change, drag ->
                        change.consume()
                        tracker.addPosition(change.uptimeMillis, offset.value + change.position)
                        scope.launch { offset.snapTo(offset.value + drag) }
                    }
                },
        ) { content() }
    }
}

private fun Modifier.goldBeveledHairline(
    cornerRadius: Dp,
    bezelColor: Color,
    light: SpatialLightState,
): Modifier = drawWithCache {
    val strokePx = 1.dp.toPx()
    val halfStroke = strokePx / 2f
    val radiusPx = (cornerRadius.toPx() - halfStroke).coerceAtLeast(0f)
    val shiftX = light.tiltX.coerceIn(-1f, 1f) * size.width * 0.25f
    val shiftY = light.tiltY.coerceIn(-1f, 1f) * size.height * 0.25f
    val brush = Brush.linearGradient(
        0.0f to bezelColor,
        0.48f to bezelColor.copy(alpha = bezelColor.alpha * 0.55f),
        1.0f to bezelColor.copy(alpha = bezelColor.alpha * 0.85f),
        start = Offset((shiftX).coerceAtLeast(0f), (shiftY).coerceAtLeast(0f)),
        end = Offset(size.width + shiftX.coerceAtMost(0f), size.height + shiftY.coerceAtMost(0f)),
    )
    val stroke = Stroke(width = strokePx)
    onDrawWithContent {
        drawContent()
        drawRoundRect(
            brush = brush,
            topLeft = Offset(halfStroke, halfStroke),
            size = Size((size.width - strokePx).coerceAtLeast(1f), (size.height - strokePx).coerceAtLeast(1f)),
            cornerRadius = CornerRadius(radiusPx, radiusPx),
            style = stroke,
        )
    }
}

private val PipCornerRadius = 20.dp
private val PipCardShape = RoundedCornerShape(PipCornerRadius)
private const val GOLD_BEZEL_ALPHA = 0.7f
