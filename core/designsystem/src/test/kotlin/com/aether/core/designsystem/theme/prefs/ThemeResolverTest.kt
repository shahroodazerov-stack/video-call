package com.aether.core.designsystem.theme.prefs

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.ContrastMath
import com.aether.core.designsystem.theme.DynamicSeed
import com.aether.core.designsystem.theme.WcagLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ThemeResolverTest {

    @Test
    fun `system mode follows the device`() {
        val prefs = ThemePreferences(darkPalette = AetherPalette.BotanicalDusk, lightPalette = AetherPalette.SolarWarmth)
        assertEquals(AetherPalette.BotanicalDusk, ThemeResolver.resolve(prefs, systemDark = true, dynamicSeed = null).colors.palette)
        assertEquals(AetherPalette.SolarWarmth, ThemeResolver.resolve(prefs, systemDark = false, dynamicSeed = null).colors.palette)
    }

    @Test
    fun `forced modes ignore the device`() {
        assertEquals(false, ThemeResolver.resolve(ThemePreferences(mode = ThemeMode.Light), true, null).colors.isDark)
        assertEquals(true, ThemeResolver.resolve(ThemePreferences(mode = ThemeMode.Dark), false, null).colors.isDark)
    }

    @Test
    fun `high contrast bubbles apply to porcelain`() {
        val resolved = ThemeResolver.resolve(ThemePreferences(mode = ThemeMode.Light, highContrastBubbles = true), false, null)
        assertEquals(AetherColorSchemes.porcelainStudioHighContrast, resolved.colors)
    }

    @Test
    fun `dynamic seed applies only when enabled`() {
        val seed = DynamicSeed(Color(0xFFB00020), Color(0xFFFFDAD6), Color(0xFF775651), Color(0xFF201A19))
        val off = ThemeResolver.resolve(ThemePreferences(mode = ThemeMode.Dark), false, seed)
        val on = ThemeResolver.resolve(ThemePreferences(mode = ThemeMode.Dark, useDynamicColor = true), false, seed)
        assertEquals(AetherColorSchemes.obsidianVelvet, off.colors)
        assertNotEquals(off.colors.accent, on.colors.accent)
    }

    @Test
    fun `accent hue recolours expressive roles and keeps contrast`() {
        listOf(ThemeMode.Dark, ThemeMode.Light).forEach { mode ->
            (0 until 360 step 15).forEach { hue ->
                val prefs = ThemePreferences(mode = mode, accentHue = hue.toFloat())
                val resolved = ThemeResolver.resolve(prefs, false, null)
                val c = resolved.colors
                assertEquals(hue.toFloat(), AccentHue.toHsl(c.outgoingBubbleStart).hue, 3f)
                assertEquals(hue.toFloat(), AccentHue.toHsl(c.causticGlow).hue, 3f)
                listOf(c.outgoingBubbleStart, c.outgoingBubbleEnd).forEach {
                    assertTrue(ContrastMath.contrastRatio(c.onOutgoingBubble, it) >= WcagLevel.AA.minimumRatio, "hue $hue")
                }
                assertTrue(ContrastMath.contrastRatio(c.onAccent, c.accent) >= WcagLevel.AA.minimumRatio, "hue $hue")
            }
        }
    }

    @Test
    fun `bubble radius wallpaper and tactile sound settings flow through`() {
        val defaults = ThemeResolver.resolve(ThemePreferences(), false, null)
        assertEquals(false, defaults.tactileSoundsEnabled)

        val prefs = ThemePreferences(
            bubbleCornerRadiusDp = 10f,
            wallpaperBlur = 0.5f,
            wallpaperDim = 0.2f,
            tactileSoundsEnabled = true,
        )
        val resolved = ThemeResolver.resolve(prefs, false, null)
        assertEquals(10.dp, resolved.bubbleGeometry.outerRadius)
        assertEquals(5.dp, resolved.bubbleGeometry.innerRadius)
        assertEquals(WallpaperSettings(0.5f, 0.2f, false), resolved.wallpaper)
        assertEquals(true, resolved.tactileSoundsEnabled)
    }

    @Test
    fun `hsl conversion round trips`() {
        listOf(Color(0xFF0B6D73), Color(0xFF1CB8B8), Color(0xFFB84414), Color(0xFF808080)).forEach { color ->
            val back = AccentHue.fromHsl(AccentHue.toHsl(color))
            assertEquals(color.red, back.red, 0.004f)
            assertEquals(color.green, back.green, 0.004f)
            assertEquals(color.blue, back.blue, 0.004f)
        }
    }
}
