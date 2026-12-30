package com.aether.core.designsystem.theme.prefs

import androidx.datastore.core.CorruptionException
import com.aether.core.designsystem.theme.AetherPalette
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ThemePreferencesSerializerTest {

    @Test
    fun `round trips every field`() = runTest {
        val prefs = ThemePreferences(
            mode = ThemeMode.Dark,
            lightPalette = AetherPalette.SolarWarmth,
            darkPalette = AetherPalette.AmoledPitch,
            useDynamicColor = true,
            accentHue = 210f,
            bubbleCornerRadiusDp = 14f,
            highContrastBubbles = true,
            wallpaperBlur = 0.4f,
            wallpaperDim = 0.3f,
            lowPowerWallpaper = true,
            hapticsEnabled = false,
            tactileSoundsEnabled = true,
        )
        val out = ByteArrayOutputStream()
        ThemePreferencesSerializer.writeTo(prefs, out)
        assertEquals(prefs, ThemePreferencesSerializer.readFrom(ByteArrayInputStream(out.toByteArray())))
    }

    @Test
    fun `unknown keys are ignored and missing keys default`() = runTest {
        val json = """{"mode":"Light","futureFeature":42}"""
        val prefs = ThemePreferencesSerializer.readFrom(ByteArrayInputStream(json.toByteArray()))
        assertEquals(ThemeMode.Light, prefs.mode)
        assertEquals(ThemePreferences().darkPalette, prefs.darkPalette)
        assertEquals(false, prefs.tactileSoundsEnabled)
    }

    @Test
    fun `garbage raises CorruptionException`() = runTest {
        assertThrows<CorruptionException> { ThemePreferencesSerializer.readFrom(ByteArrayInputStream("{nope".toByteArray())) }
        val badEnum = """{"mode":"Sepia"}"""
        assertThrows<CorruptionException> { ThemePreferencesSerializer.readFrom(ByteArrayInputStream(badEnum.toByteArray())) }
    }

    @Test
    fun `sanitize clamps ranges and fixes mismatched palette slots`() {
        val s = ThemePreferences(
            accentHue = -30f,
            bubbleCornerRadiusDp = 99f,
            wallpaperBlur = 2f,
            wallpaperDim = -1f,
            lightPalette = AetherPalette.BotanicalDusk,
            darkPalette = AetherPalette.SolarWarmth,
        ).sanitized()
        assertEquals(330f, s.accentHue)
        assertEquals(28f, s.bubbleCornerRadiusDp)
        assertEquals(1f, s.wallpaperBlur)
        assertEquals(0f, s.wallpaperDim)
        assertEquals(AetherPalette.PorcelainStudio, s.lightPalette)
        assertEquals(AetherPalette.ObsidianVelvet, s.darkPalette)
        assertNull(ThemePreferences(accentHue = Float.NaN).sanitized().accentHue)
    }
}
