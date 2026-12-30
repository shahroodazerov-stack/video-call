package com.aether.core.designsystem.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme

private val SwitchWidth = 56.dp
private val SwitchHeight = 32.dp
private val ThumbWidth = 26.dp
private val ThumbHeight = 24.dp
private val ThumbPadding = 4.dp

/**
 * Tactile 3D optical-crystal switch: a recessed carved ceramic track housing a glowing Nishapur turquoise
 * optical-glass capsule thumb that glides on a damped spring with mechanical haptic detents and subtle inner
 * caustic glow when checked.
 */
@Composable
fun AetherCrystalSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrast = LocalAetherHighContrast.current
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = motion.tactilePress(),
        label = "crystalSwitchProgress",
    )

    Canvas(
        modifier = modifier
            .size(width = SwitchWidth, height = SwitchHeight)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onValueChange = { next ->
                    haptics.onMechanicalDetent()
                    soundEffects.play(TactileSound.DetentTick)
                    onCheckedChange(next)
                },
            ),
    ) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        val visualProgress = if (rtl) 1f - progress else progress
        val pad = ThumbPadding.toPx()
        val thumbW = ThumbWidth.toPx()
        val thumbH = ThumbHeight.toPx()
        val travel = (size.width - thumbW - pad * 2f).coerceAtLeast(0f)
        val thumbLeft = pad + travel * visualProgress
        val thumbTop = (size.height - thumbH) / 2f
        val thumbCenter = Offset(thumbLeft + thumbW / 2f, size.height / 2f)

        drawSwitchTrack(
            colors = colors,
            progress = progress,
            thumbCenter = thumbCenter,
            enabled = enabled,
            eco = eco,
            highContrast = highContrast,
        )
        drawSwitchThumb(
            colors = colors,
            topLeft = Offset(thumbLeft, thumbTop),
            thumbSize = Size(thumbW, thumbH),
            progress = progress,
            light = light,
            enabled = enabled,
            eco = eco,
        )
    }
}

private fun DrawScope.drawSwitchTrack(
    colors: AetherColorScheme,
    progress: Float,
    thumbCenter: Offset,
    enabled: Boolean,
    eco: Boolean,
    highContrast: Boolean,
) {
    val cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
    val trackRecessTop = if (colors.isDark) {
        lerp(colors.canvas, colors.ceramicBevelShadow, 0.55f)
    } else {
        lerp(colors.hairline, colors.ceramicBevelShadow, 0.25f)
    }
    val trackBase = if (colors.isDark) colors.surface else lerp(colors.surface, colors.hairline, 0.45f)
    val trackBottom = lerp(trackBase, colors.ceramicBevelLight, 0.22f)

    // Carved recessed ceramic groove.
    drawRoundRect(
        brush = Brush.verticalGradient(
            0.0f to trackRecessTop,
            0.48f to trackBase,
            1.0f to trackBottom,
        ),
        cornerRadius = cornerRadius,
    )

    // Inner luminous turquoise caustic wash when ON.
    if (enabled && progress > 0.01f) {
        val washAlpha = progress * (if (colors.isDark) 0.58f else 0.34f)
        drawRoundRect(
            brush = Brush.horizontalGradient(
                listOf(
                    colors.outgoingBubbleStart.copy(alpha = washAlpha),
                    colors.outgoingBubbleEnd.copy(alpha = washAlpha * 0.85f),
                ),
            ),
            cornerRadius = cornerRadius,
        )
        if (!eco) {
            val causticRadius = (size.width * 0.55f).coerceAtLeast(1f)
            drawRoundRect(
                brush = Brush.radialGradient(
                    0.0f to colors.causticGlow.copy(alpha = 0.42f * progress),
                    0.65f to colors.causticGlow.copy(alpha = 0.12f * progress),
                    1.0f to Color.Transparent,
                    center = thumbCenter,
                    radius = causticRadius,
                ),
                cornerRadius = cornerRadius,
            )
        }
    }

    // Crisp recessed rim framing (high-contrast ink outline when enabled).
    val rimColor = when {
        highContrast -> colors.ink
        !enabled -> colors.hairline.copy(alpha = 0.5f)
        else -> lerp(colors.hairline, colors.specularHighlight, 0.18f + 0.42f * progress)
    }
    val rimStroke = Stroke(width = if (highContrast) 1.5.dp.toPx() else 0.85.dp.toPx())
    val inset = rimStroke.width / 2f
    drawRoundRect(
        color = rimColor,
        topLeft = Offset(inset, inset),
        size = Size((size.width - rimStroke.width).coerceAtLeast(1f), (size.height - rimStroke.width).coerceAtLeast(1f)),
        cornerRadius = cornerRadius,
        style = rimStroke,
    )
}

private fun DrawScope.drawSwitchThumb(
    colors: AetherColorScheme,
    topLeft: Offset,
    thumbSize: Size,
    progress: Float,
    light: SpatialLightState,
    enabled: Boolean,
    eco: Boolean,
) {
    val thumbRadius = CornerRadius(thumbSize.height / 2f, thumbSize.height / 2f)
    val center = Offset(topLeft.x + thumbSize.width / 2f, topLeft.y + thumbSize.height / 2f)

    // Subtle under-thumb caustic bloom when active.
    if (!eco && enabled && progress > 0.05f) {
        val auraRadius = thumbSize.width * 0.78f
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to colors.causticGlow.copy(alpha = 0.36f * progress),
                0.65f to colors.causticGlow.copy(alpha = 0.10f * progress),
                1.0f to Color.Transparent,
                center = Offset(center.x, center.y + 1.5.dp.toPx()),
                radius = auraRadius,
            ),
            radius = auraRadius,
            center = Offset(center.x, center.y + 1.5.dp.toPx()),
        )
    }

    val offTop = if (enabled) lerp(colors.surfaceElevated, colors.ink, 0.24f) else colors.surfaceElevated
    val offMid = if (enabled) lerp(colors.surfaceElevated, colors.inkSecondary, 0.28f) else colors.surface
    val offDeep = if (enabled) colors.surface else colors.surface

    val onTop = if (enabled) lerp(colors.causticGlow, Color.White, 0.42f) else colors.surfaceElevated
    val onMid = if (enabled) colors.accent else colors.surface
    val onDeep = if (enabled) colors.outgoingBubbleStart else colors.surface

    val focus = Offset(
        x = center.x + thumbSize.width * (light.tiltX.coerceIn(-1f, 1f) * 0.18f - 0.10f),
        y = center.y + thumbSize.height * (light.tiltY.coerceIn(-1f, 1f) * 0.18f - 0.16f),
    )

    drawRoundRect(
        brush = Brush.radialGradient(
            0.0f to lerp(offTop, onTop, progress),
            0.55f to lerp(offMid, onMid, progress),
            1.0f to lerp(offDeep, onDeep, progress),
            center = focus,
            radius = thumbSize.width * 0.95f,
        ),
        topLeft = topLeft,
        size = thumbSize,
        cornerRadius = thumbRadius,
    )

    // Delicate top-arc convex glass specular dome.
    if (!eco && enabled) {
        val specularHeight = thumbSize.height * 0.44f
        drawRoundRect(
            brush = Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.24f + 0.26f * progress),
                1.0f to Color.Transparent,
                startY = topLeft.y + 1.dp.toPx(),
                endY = topLeft.y + specularHeight,
            ),
            topLeft = Offset(topLeft.x + 2.dp.toPx(), topLeft.y + 1.dp.toPx()),
            size = Size((thumbSize.width - 4.dp.toPx()).coerceAtLeast(1f), specularHeight),
            cornerRadius = CornerRadius(specularHeight / 2f, specularHeight / 2f),
        )
    }

    // Precision brushed champagne-gold hairline rim around the capsule thumb.
    val thumbRim = Brush.linearGradient(
        0.0f to colors.specularHighlight.copy(alpha = if (enabled) 0.30f + 0.45f * progress else 0.14f),
        1.0f to Color.Black.copy(alpha = 0.26f),
        start = topLeft,
        end = Offset(topLeft.x + thumbSize.width, topLeft.y + thumbSize.height),
    )
    val rimStroke = Stroke(width = 0.75.dp.toPx())
    drawRoundRect(
        brush = thumbRim,
        topLeft = topLeft,
        size = thumbSize,
        cornerRadius = thumbRadius,
        style = rimStroke,
    )
}
