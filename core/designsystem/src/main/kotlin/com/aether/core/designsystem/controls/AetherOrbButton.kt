package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme

/** Material finish of a 3D spherical [AetherOrbButton]. */
enum class OrbStyle {
    SmokedGlass,
    TurquoiseCrystal,
    BrushedGold,
    RubyDanger,
}

/** Resolved 3D optical palette for an [AetherOrbButton]; immutable for Compose skippability. */
@Immutable
data class OrbMaterialTokens(
    val domeHighlight: Color,
    val bodyMid: Color,
    val bodyDeep: Color,
    val rimHighlight: Color,
    val glowColor: Color,
    val glowAlpha: Float,
    val contentColor: Color,
)

/** Pure material resolution for [AetherOrbButton], unit-tested across all styles and states. */
object OrbStyleMath {
    private val BasaltInk = Color(0xFF0B0E12)
    private val BronzeShadow = Color(0xFF4A381C)
    private val RubyHighlight = Color(0xFFFFA5A8)
    private val RubyShadow = Color(0xFF4A0A0D)

    fun resolve(style: OrbStyle, active: Boolean, enabled: Boolean, colors: AetherColorScheme): OrbMaterialTokens {
        if (!enabled) {
            return OrbMaterialTokens(
                domeHighlight = colors.surfaceElevated,
                bodyMid = colors.surface,
                bodyDeep = colors.surface,
                rimHighlight = colors.hairline,
                glowColor = Color.Transparent,
                glowAlpha = 0f,
                contentColor = colors.inkTertiary,
            )
        }
        return when (style) {
            OrbStyle.SmokedGlass -> resolveSmokedGlass(active, colors)
            OrbStyle.TurquoiseCrystal -> resolveTurquoise(active, colors)
            OrbStyle.BrushedGold -> resolveBrushedGold(active, colors)
            OrbStyle.RubyDanger -> resolveRubyDanger(active, colors)
        }
    }

    fun soundFor(style: OrbStyle): TactileSound = when (style) {
        OrbStyle.TurquoiseCrystal -> TactileSound.CrystalPop
        OrbStyle.BrushedGold -> TactileSound.SoftChime
        OrbStyle.SmokedGlass, OrbStyle.RubyDanger -> TactileSound.CeramicClick
    }

    private fun resolveSmokedGlass(active: Boolean, colors: AetherColorScheme): OrbMaterialTokens {
        val baseTop = if (active) {
            lerp(colors.surfaceElevated, colors.causticGlow, 0.30f)
        } else {
            lerp(colors.surfaceElevated, colors.ceramicBevelLight, 0.16f)
        }
        val baseMid = if (active) lerp(colors.surface, colors.outgoingBubbleStart, 0.34f) else colors.surface
        val baseDeep = lerp(colors.surface, colors.canvas, 0.45f)
        return OrbMaterialTokens(
            domeHighlight = baseTop,
            bodyMid = baseMid,
            bodyDeep = baseDeep,
            rimHighlight = if (active) colors.specularHighlight else colors.ceramicBevelLight,
            glowColor = if (active) colors.causticGlow else colors.specularHighlight,
            glowAlpha = if (active) 0.28f else 0.10f,
            contentColor = if (active) colors.accent else colors.ink,
        )
    }

    private fun resolveTurquoise(active: Boolean, colors: AetherColorScheme): OrbMaterialTokens = OrbMaterialTokens(
        domeHighlight = lerp(colors.outgoingBubbleEnd, Color.White, if (active) 0.26f else 0.18f),
        bodyMid = colors.outgoingBubbleEnd,
        bodyDeep = colors.outgoingBubbleStart,
        rimHighlight = colors.specularHighlight,
        glowColor = colors.causticGlow,
        glowAlpha = if (active) 0.38f else 0.28f,
        contentColor = colors.onOutgoingBubble,
    )

    private fun resolveBrushedGold(active: Boolean, colors: AetherColorScheme): OrbMaterialTokens = OrbMaterialTokens(
        domeHighlight = lerp(colors.specularHighlight, Color.White, if (active) 0.42f else 0.32f),
        bodyMid = colors.specularHighlight,
        bodyDeep = lerp(colors.specularHighlight, BronzeShadow, 0.42f),
        rimHighlight = lerp(colors.specularHighlight, Color.White, 0.45f),
        glowColor = colors.specularHighlight,
        glowAlpha = if (active) 0.30f else 0.22f,
        contentColor = BasaltInk,
    )

    private fun resolveRubyDanger(active: Boolean, colors: AetherColorScheme): OrbMaterialTokens = OrbMaterialTokens(
        domeHighlight = lerp(colors.rubyDanger, RubyHighlight, if (active) 0.36f else 0.24f),
        bodyMid = colors.rubyDanger,
        bodyDeep = lerp(colors.rubyDanger, RubyShadow, 0.46f),
        rimHighlight = lerp(colors.rubyDanger, Color.White, 0.38f),
        glowColor = colors.rubyDanger,
        glowAlpha = if (active) 0.36f else 0.28f,
        contentColor = Color.White,
    )
}

/**
 * Spherical 3D hardware orb button with specular top-arc dome reflection, inner depth rim, caustic floor glow,
 * and weighted 3D tactile tilt & spring bounce. Used for call hardware controls, floating reaction orbs,
 * voice play/send spheres, and discreet stealth edge triggers.
 */
@Composable
fun AetherOrbButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    style: OrbStyle = OrbStyle.SmokedGlass,
    active: Boolean = false,
    enabled: Boolean = true,
    haptic: HapticEvent = HapticEvent.CeramicTap,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val material = remember(style, active, enabled, colors) {
        OrbStyleMath.resolve(style, active, enabled, colors)
    }
    val tactileSpec = remember(size, haptic, style) {
        TactilePressSpec(
            pressedScale = 0.92f,
            maxTiltDegrees = 6.2f,
            rippleMaxRadiusDp = (size.value * 1.35f).coerceAtLeast(56f),
            hapticEvent = haptic,
            sound = OrbStyleMath.soundFor(style),
        )
    }

    Box(
        modifier = modifier
            .size(size)
            .aetherTactilePress(
                enabled = enabled,
                spec = tactileSpec,
                causticColor = material.glowColor,
            )
            .orbSphereSurface(
                material = material,
                light = if (eco) SpatialLightState.StudioDefault else light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                this.contentDescription = contentDescription
                if (active) this.selected = true
            },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides material.contentColor) {
            content()
        }
    }
}

private fun Modifier.orbSphereSurface(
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
        0.0f to material.rimHighlight.copy(alpha = if (eco) 0.42f else 0.64f),
        0.48f to material.rimHighlight.copy(alpha = 0.14f),
        1.0f to Color.Black.copy(alpha = 0.32f),
        start = Offset(0f, 0f),
        end = Offset(size.width, size.height),
    )
    val (causticDx, causticDy) = SpatialLightMath.causticOffset(light, maxShiftPx = 5.dp.toPx())
    val causticCenter = Offset(center.x + causticDx, center.y + radius * 0.32f + causticDy)
    val causticRadius = radius * 1.38f
    val causticBrush = if (!eco && material.glowAlpha > 0f) {
        Brush.radialGradient(
            0.0f to material.glowColor.copy(alpha = material.glowAlpha),
            0.55f to material.glowColor.copy(alpha = material.glowAlpha * 0.28f),
            1.0f to Color.Transparent,
            center = causticCenter,
            radius = causticRadius,
        )
    } else {
        null
    }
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
        if (causticBrush != null) {
            drawCircle(brush = causticBrush, radius = causticRadius, center = causticCenter)
        }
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
