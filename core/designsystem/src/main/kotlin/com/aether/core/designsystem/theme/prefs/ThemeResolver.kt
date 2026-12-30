package com.aether.core.designsystem.theme.prefs

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.bubble.BubbleGeometry
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.ContrastMath
import com.aether.core.designsystem.theme.DynamicColorBlending
import com.aether.core.designsystem.theme.DynamicSeed
import com.aether.core.designsystem.theme.WcagLevel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.collections.immutable.ImmutableList

/** Chat wallpaper treatment chosen by the user. */
@Immutable
data class WallpaperSettings(
    val blur: Float = 0f,
    val dim: Float = 0f,
    val lowPower: Boolean = false,
    /** Mesh colours of the chosen gallery preset; `null` uses the palette's own mesh. */
    val meshColors: ImmutableList<Color>? = null,
)

/** Everything [com.aether.core.designsystem.theme.AetherTheme] needs, derived purely from preferences. */
@Immutable
data class ResolvedTheme(
    val colors: AetherColorScheme,
    val bubbleGeometry: BubbleGeometry,
    val wallpaper: WallpaperSettings,
    val hapticsEnabled: Boolean,
    val chatTextScale: Float = ThemePreferences.DEFAULT_CHAT_TEXT_SCALE,
    val tactileSoundsEnabled: Boolean = false,
)

object ThemeResolver {
    fun isDark(preferences: ThemePreferences, systemDark: Boolean): Boolean = when (preferences.mode) {
        ThemeMode.System -> systemDark
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }

    /** [dynamicSeed] is the Material You seed when the user enabled dynamic color and the device supports it. */
    fun resolve(preferences: ThemePreferences, systemDark: Boolean, dynamicSeed: DynamicSeed?): ResolvedTheme {
        val prefs = preferences.sanitized()
        val dark = isDark(prefs, systemDark)
        val palette = if (dark) prefs.darkPalette else prefs.lightPalette
        var colors = AetherColorSchemes.forPalette(palette, prefs.highContrastBubbles)
        if (prefs.useDynamicColor && dynamicSeed != null) colors = DynamicColorBlending.blend(colors, dynamicSeed)
        prefs.accentHue?.let { colors = AccentHue.apply(colors, it) }
        return ResolvedTheme(
            colors = colors,
            bubbleGeometry = BubbleGeometry(
                outerRadius = prefs.bubbleCornerRadiusDp.dp,
                innerRadius = min(BubbleGeometry().innerRadius.value, prefs.bubbleCornerRadiusDp / 2f).dp,
            ),
            wallpaper = WallpaperSettings(
                prefs.wallpaperBlur,
                prefs.wallpaperDim,
                prefs.lowPowerWallpaper,
                prefs.meshWallpaper.colors(dark),
            ),
            hapticsEnabled = prefs.hapticsEnabled,
            chatTextScale = prefs.chatTextScale,
            tactileSoundsEnabled = prefs.tactileSoundsEnabled,
        )
    }
}

/** HSL helpers and the custom-accent recolouring. */
object AccentHue {
    @Immutable
    data class Hsl(val hue: Float, val saturation: Float, val lightness: Float, val alpha: Float = 1f)

    fun toHsl(color: Color): Hsl {
        val r = color.red
        val g = color.green
        val b = color.blue
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val l = (maxC + minC) / 2f
        val d = maxC - minC
        if (d == 0f) return Hsl(0f, 0f, l, color.alpha)
        val s = d / (1f - abs(2f * l - 1f))
        val h = when (maxC) {
            r -> 60f * (((g - b) / d) % 6f)
            g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        return Hsl((h + 360f) % 360f, s.coerceIn(0f, 1f), l, color.alpha)
    }

    fun fromHsl(hsl: Hsl): Color = Color.hsl(((hsl.hue % 360f) + 360f) % 360f, hsl.saturation, hsl.lightness, hsl.alpha)

    fun withHue(color: Color, hue: Float): Color = toHsl(color).let { fromHsl(it.copy(hue = hue)) }

    /**
     * Re-hues the expressive roles (accent, caustic glow, outgoing gradient, story halo, presence) to [hue] while
     * preserving each role's saturation/lightness and the gradient's internal hue offset, then re-verifies WCAG
     * contrast.
     */
    fun apply(scheme: AetherColorScheme, hue: Float): AetherColorScheme {
        val startHsl = toHsl(scheme.outgoingBubbleStart)
        val endHsl = toHsl(scheme.outgoingBubbleEnd)
        val gradientOffset = endHsl.hue - startHsl.hue
        val recoloured = scheme.copy(
            accent = legible(withHue(scheme.accent, hue), scheme.onAccent),
            causticGlow = withHue(scheme.causticGlow, hue),
            online = withHue(scheme.online, hue),
            closeFriends = withHue(scheme.closeFriends, hue),
            outgoingBubbleStart = legible(fromHsl(startHsl.copy(hue = hue)), scheme.onOutgoingBubble),
            outgoingBubbleEnd = legible(fromHsl(endHsl.copy(hue = hue + gradientOffset)), scheme.onOutgoingBubble),
            storyRingStart = withHue(scheme.storyRingStart, hue),
        )
        return DynamicColorBlending.repairContrast(recoloured)
    }

    /**
     * Hue rotation changes perceived luminance (yellow is far brighter than blue at equal HSL lightness), so walk the
     * container's lightness away from its [content] colour until the pair meets WCAG AA, keeping hue and saturation.
     */
    fun legible(container: Color, content: Color): Color {
        val hsl = toHsl(container)
        val contentIsLight = ContrastMath.relativeLuminance(content) > ContrastMath.relativeLuminance(container)
        val step = if (contentIsLight) -LIGHTNESS_STEP else LIGHTNESS_STEP
        var lightness = hsl.lightness
        var candidate = container
        while (ContrastMath.contrastRatio(content, candidate) < WcagLevel.AA.minimumRatio && lightness in 0f..1f) {
            lightness = (lightness + step).coerceIn(0f, 1f)
            candidate = fromHsl(hsl.copy(lightness = lightness))
            if (lightness == 0f || lightness == 1f) break
        }
        return candidate
    }

    private const val LIGHTNESS_STEP = 0.01f
}
