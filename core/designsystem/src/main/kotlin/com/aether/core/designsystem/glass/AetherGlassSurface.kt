package com.aether.core.designsystem.glass

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
 * Frosted-glass container: hardware backdrop blur through `RenderEffect` (via Haze) on API 31+, a grain overlay that
 * hides blur banding, a 1dp specular highlight along the top edge, and a translucent fallback on API 26–30.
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
    val outline = border ?: colors.ink.takeIf { LocalAetherHighContrast.current }
    val activeHaze = if (eco) null else hazeState
    val mode = GlassRendering.mode(Build.VERSION.SDK_INT, hasBackdropSource = activeHaze != null)
    val fallbackTint = GlassRendering.fallbackTint(tint, spec)
    val backdrop = if (activeHaze != null) {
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
            blurEnabled = mode == GlassMode.Blur
        }
    } else {
        Modifier.background(fallbackTint)
    }
    Box(
        modifier = modifier
            .then(if (shadowElevation > 0.dp && !eco) Modifier.shadow(shadowElevation, shape, clip = false) else Modifier)
            .clip(shape)
            .then(backdrop)
            .glassFinish(shape, spec, outline, eco = eco),
        content = content,
    )
}

/** Grain overlay + specular top-edge highlight (+ optional hairline border), cached per size. */
fun Modifier.glassFinish(shape: Shape, spec: GlassSpec, border: Color?, eco: Boolean = false): Modifier = drawWithCache {
    val noiseBrush = if (eco) null else ShaderBrush(ImageShader(NoiseTexture.tile, TileMode.Repeated, TileMode.Repeated))
    val outline = shape.createOutline(size, layoutDirection, this)
    val falloff = (spec.highlightFalloff.toPx() / size.height.coerceAtLeast(1f)).coerceIn(0.01f, 1f)
    val highlight = if (eco) {
        null
    } else {
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = spec.highlightAlpha),
            falloff to Color.White.copy(alpha = 0f),
        )
    }
    // The outline is clipped by the surface shape, so a 2dp stroke leaves exactly 1dp visible inside the edge.
    val stroke = Stroke(width = 2.dp.toPx())
    onDrawWithContent {
        if (noiseBrush != null) drawRect(noiseBrush, alpha = spec.noiseAlpha)
        if (border != null) drawOutline(outline, border, style = stroke)
        if (highlight != null) drawOutline(outline, highlight, style = stroke)
        drawContent()
    }
}
