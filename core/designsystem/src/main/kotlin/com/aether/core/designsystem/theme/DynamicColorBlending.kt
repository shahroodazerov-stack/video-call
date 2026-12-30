package com.aether.core.designsystem.theme

import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import kotlinx.collections.immutable.toPersistentList

/** The handful of Material You roles Aether blends from the wallpaper-derived system palette. */
@Immutable
data class DynamicSeed(
    val primary: Color,
    val primaryContainer: Color,
    val tertiary: Color,
    val surface: Color,
)

/**
 * Material You blending. Rather than replacing the handcrafted palette with the system scheme, Aether pulls its
 * expressive roles (bubbles, accent, story halo, wallpaper mesh) towards the wallpaper hues by [strength] and
 * tints neutrals only lightly, then re-verifies every text pairing against WCAG so blending can never ship an
 * illegible combination.
 */
object DynamicColorBlending {
    const val DEFAULT_STRENGTH = 0.65f
    private const val NEUTRAL_TINT_RATIO = 0.12f

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
    fun isSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.S

    fun blend(base: AetherColorScheme, seed: DynamicSeed, strength: Float = DEFAULT_STRENGTH): AetherColorScheme {
        val t = strength.coerceIn(0f, 1f)
        val neutral = t * NEUTRAL_TINT_RATIO
        val blended = base.copy(
            canvas = lerp(base.canvas, seed.surface, neutral),
            surface = lerp(base.surface, seed.surface, neutral),
            surfaceElevated = lerp(base.surfaceElevated, seed.surface, neutral),
            surfaceGlass = lerp(base.surfaceGlass, seed.surface.copy(alpha = base.surfaceGlass.alpha), neutral),
            outgoingBubbleStart = lerp(base.outgoingBubbleStart, if (base.isDark) seed.primary else seed.primaryContainer, t),
            outgoingBubbleEnd = lerp(base.outgoingBubbleEnd, if (base.isDark) seed.tertiary else seed.primaryContainer, t),
            accent = lerp(base.accent, seed.primary, t),
            causticGlow = lerp(base.causticGlow, seed.primary, t),
            storyRingStart = lerp(base.storyRingStart, seed.primary, t),
            storyRingEnd = lerp(base.storyRingEnd, seed.tertiary, t),
            meshColors = base.meshColors.mapIndexed { index, color ->
                when (index) {
                    0 -> lerp(color, seed.surface, neutral)
                    1 -> lerp(color, seed.primary, t * 0.4f)
                    2 -> lerp(color, seed.tertiary, t * 0.4f)
                    else -> lerp(color, seed.primaryContainer, t * 0.4f)
                }
            }.toPersistentList(),
        )
        return repairContrast(blended)
    }

    /**
     * Re-establishes the WCAG guarantees after any palette transformation (dynamic blend or custom accent hue):
     * AAA for primary ink, AA for every bubble/accent text pairing, 3:1 for read ticks.
     */
    fun repairContrast(scheme: AetherColorScheme): AetherColorScheme {
        val outgoing = listOf(scheme.outgoingBubbleStart, scheme.outgoingBubbleEnd)
        val surfaces = listOf(scheme.canvas, scheme.surface)
        return scheme.copy(
            ink = ContrastMath.ensureContrast(scheme.ink, surfaces, WcagLevel.AAA.minimumRatio),
            inkSecondary = ContrastMath.ensureContrast(scheme.inkSecondary, surfaces, WcagLevel.AA.minimumRatio),
            onOutgoingBubble = ContrastMath.ensureContrast(scheme.onOutgoingBubble, outgoing, WcagLevel.AA.minimumRatio),
            onOutgoingBubbleSecondary = ContrastMath.ensureContrast(scheme.onOutgoingBubbleSecondary, outgoing, WcagLevel.AA.minimumRatio),
            onIncomingBubble = ContrastMath.ensureContrast(
                scheme.onIncomingBubble,
                listOf(scheme.incomingBubble),
                WcagLevel.AAA.minimumRatio,
            ),
            onIncomingBubbleSecondary = ContrastMath.ensureContrast(
                scheme.onIncomingBubbleSecondary,
                listOf(scheme.incomingBubble),
                WcagLevel.AA.minimumRatio,
            ),
            tickRead = ContrastMath.ensureContrast(scheme.tickRead, outgoing, WcagLevel.UiComponent.minimumRatio),
            onAccent = ContrastMath.ensureContrast(scheme.onAccent, listOf(scheme.accent), WcagLevel.AA.minimumRatio),
        )
    }

    /** Extracts the Material You seed from the device wallpaper palette (API 31+). */
    fun systemSeed(context: Context, dark: Boolean): DynamicSeed? {
        if (!isSupported()) return null
        val system = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        return DynamicSeed(
            primary = system.primary,
            primaryContainer = system.primaryContainer,
            tertiary = system.tertiary,
            surface = system.surface,
        )
    }
}

/** Maps Aether tokens onto Material 3 roles so stock M3 components inherit the palette. */
fun AetherColorScheme.toMaterialColorScheme(): ColorScheme {
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = outgoingBubbleStart,
        onPrimaryContainer = onOutgoingBubble,
        secondary = outgoingBubbleEnd,
        onSecondary = onOutgoingBubble,
        tertiary = storyRingEnd,
        background = canvas,
        onBackground = ink,
        surface = surface,
        onSurface = ink,
        surfaceVariant = incomingBubble,
        onSurfaceVariant = inkSecondary,
        surfaceContainerLowest = canvas,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surfaceElevated,
        surfaceContainerHighest = surfaceElevated,
        outline = inkTertiary,
        outlineVariant = hairline,
        error = error,
        onError = onError,
        scrim = scrim,
        inverseSurface = ink,
        inverseOnSurface = canvas,
    )
}
