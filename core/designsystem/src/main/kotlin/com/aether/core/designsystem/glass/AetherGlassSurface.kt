package com.aether.core.designsystem.glass

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.theme.AetherTheme
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

/**
 * The backdrop that glass surfaces blur. Provided by [com.aether.core.designsystem.scaffold.AetherScaffold] (or any
 * screen that registers content with [aetherGlassSource]); `null` means glass falls back to a translucent scrim.
 */
val LocalAetherHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * True while composing descendants inside an [aetherGlassSource] container so inline [AetherGlassSurface] nodes never
 * attach a recursive [hazeEffect] to their own ancestor source.
 */
internal val LocalInsideGlassSource = staticCompositionLocalOf { false }

/** Creates the backdrop state for a screen. */
@Composable
fun rememberAetherGlassState(): HazeState = rememberHazeState(blurEnabled = GlassRendering.isBlurSupported())

/**
 * The user's "high-contrast outlines" accessibility preference: glass surfaces without an explicit border draw an
 * ink outline so their edges stay visible over busy wallpapers.
 */
val LocalAetherHighContrast = staticCompositionLocalOf { false }

/** Registers this node's content as the backdrop that sibling glass surfaces blur. */
fun Modifier.aetherGlassSource(state: HazeState, zIndex: Float = 0f): Modifier = hazeSource(state, zIndex)

/**
 * Smoked optical-crystal glass container: hardware backdrop blur through `RenderEffect` (via Haze) on API 31+,
 * subtle mineral grain, a crisp `0.75dp` metallic hairline frame, directional champagne-gold / alabaster specular
 * rim shading driven by [LocalSpatialLight], and an ultra-lean static bevel fallback in [AetherTheme.ecoMode].
 */
@Composable
fun AetherGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(28.dp),
    tint: Color = AetherTheme.colors.surfaceGlass,
    hazeState: HazeState? = LocalAetherHazeState.current,
    spec: GlassSpec = GlassSpec(),
    shadowElevation: Dp = 0.dp,
    border: Color? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = LocalSpatialLight.current
    val insideSource = LocalInsideGlassSource.current
    val outline = border ?: colors.ink.takeIf { LocalAetherHighContrast.current }
    val activeHaze = if (eco || insideSource) null else hazeState
    val mode = GlassRendering.mode(Build.VERSION.SDK_INT, hasBackdropSource = activeHaze != null)
    val fallbackTint = GlassRendering.fallbackTint(tint, spec)
    val backdrop = if (activeHaze != null && mode == GlassMode.Blur) {
        Modifier.hazeEffect(
            state = activeHaze,
            style = HazeStyle(
                backgroundColor = colors.canvas,
                tint = HazeTint(tint),
                blurRadius = spec.blurRadius,
                noiseFactor = 0f,
                fallbackTint = HazeTint(fallbackTint),
            ),
        ) {
            blurEnabled = true
        }
    } else {
        Modifier.background(fallbackTint)
    }
    Box(
        modifier = modifier
            .then(if (shadowElevation > 0.dp && !eco) Modifier.shadow(shadowElevation, shape, clip = false) else Modifier)
            .clip(shape)
            .then(backdrop)
            .glassFinish(
                shape = shape,
                spec = spec,
                border = outline,
                eco = eco,
                specularColor = colors.specularHighlight,
                isDark = colors.isDark,
                light = light,
            ),
    ) {
        CompositionLocalProvider(LocalAetherHazeState provides null) {
            content()
        }
    }
}

/**
 * Mineral grain overlay + crisp `0.75dp` metallic hairline frame + directional specular rim highlight shifted
 * gently by [light], cached per size. In [eco] mode skips the grain shader and uses a static top bevel.
 */
fun Modifier.glassFinish(
    shape: Shape,
    spec: GlassSpec,
    border: Color?,
    eco: Boolean = false,
    specularColor: Color = Color.White,
    isDark: Boolean = true,
    light: SpatialLightState = SpatialLightState.StudioDefault,
): Modifier = drawWithCache {
    val noiseBrush = if (eco) null else NoiseTexture.brush
    val outline = shape.createOutline(size, layoutDirection, this)
    // Outlines are clipped by the surface shape, so stroking at 2× leaves the exact desired thickness inside the edge.
    val hairlineStroke = Stroke(width = (spec.hairlineWidth * 2f).toPx())
    val highlightStroke = Stroke(width = (spec.hairlineWidth * SPECULAR_STROKE_SCALE).toPx())
    val borderStroke = Stroke(width = 2.dp.toPx())

    val activeLight = if (eco) SpatialLightState.StudioDefault else light
    val rimPeak = GlassRendering.specularRimColor(specularColor, isDark, spec.highlightAlpha)
    val rimMid = specularColor.copy(alpha = if (isDark) spec.highlightAlpha * RIM_MID_DARK_FACTOR else RIM_MID_LIGHT_ALPHA)

    val shiftX = activeLight.tiltX.coerceIn(-1f, 1f) * size.width * SPECULAR_SHIFT_X
    val shiftY = activeLight.tiltY.coerceIn(-1f, 1f) * size.height * SPECULAR_SHIFT_Y
    val startOffset = Offset(
        x = (size.width * 0.36f + shiftX).coerceIn(0f, size.width),
        y = shiftY.coerceAtMost(0f),
    )
    val falloffPx = spec.highlightFalloff.toPx().coerceAtLeast(1f)
    val endOffset = Offset(
        x = (size.width * 0.64f - shiftX * 0.5f).coerceIn(0f, size.width),
        y = (falloffPx * SPECULAR_FALLOFF_MULTIPLIER).coerceAtMost(size.height.coerceAtLeast(1f)),
    )

    val directionalSpecular = if (eco) {
        Brush.verticalGradient(
            0f to rimPeak.copy(alpha = rimPeak.alpha * ECO_BEVEL_FACTOR),
            ECO_BEVEL_STOP to Color.Transparent,
            startY = 0f,
            endY = size.height.coerceAtLeast(1f),
        )
    } else {
        Brush.linearGradient(
            0f to rimPeak,
            SPECULAR_MID_STOP to rimMid,
            1f to Color.Transparent,
            start = startOffset,
            end = endOffset,
        )
    }

    val metallicFrame = Brush.linearGradient(
        0f to specularColor.copy(alpha = if (isDark) METALLIC_TOP_DARK else METALLIC_TOP_LIGHT),
        0.52f to specularColor.copy(alpha = if (isDark) METALLIC_MID_DARK else METALLIC_MID_LIGHT),
        1f to specularColor.copy(alpha = if (isDark) METALLIC_BOTTOM_DARK else METALLIC_BOTTOM_LIGHT),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )

    onDrawWithContent {
        if (noiseBrush != null) drawRect(noiseBrush, alpha = spec.noiseAlpha)
        drawContent()
        drawOutline(outline, metallicFrame, style = hairlineStroke)
        if (border != null) drawOutline(outline, border, style = borderStroke)
        drawOutline(outline, directionalSpecular, style = highlightStroke)
    }
}

private const val SPECULAR_STROKE_SCALE = 2.6f
private const val SPECULAR_SHIFT_X = 0.24f
private const val SPECULAR_SHIFT_Y = 0.14f
private const val SPECULAR_FALLOFF_MULTIPLIER = 2.2f
private const val SPECULAR_MID_STOP = 0.48f
private const val RIM_MID_DARK_FACTOR = 0.36f
private const val RIM_MID_LIGHT_ALPHA = 0.14f
private const val ECO_BEVEL_FACTOR = 0.75f
private const val ECO_BEVEL_STOP = 0.35f
private const val METALLIC_TOP_DARK = 0.22f
private const val METALLIC_MID_DARK = 0.10f
private const val METALLIC_BOTTOM_DARK = 0.04f
private const val METALLIC_TOP_LIGHT = 0.26f
private const val METALLIC_MID_LIGHT = 0.14f
private const val METALLIC_BOTTOM_LIGHT = 0.06f
