package com.aether.feature.settings.theme

import androidx.datastore.core.DataStoreFactory
import app.cash.turbine.test
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.prefs.ThemeMode
import com.aether.core.designsystem.theme.prefs.ThemePreferencesRepository
import com.aether.core.designsystem.theme.prefs.ThemePreferencesSerializer
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import com.aether.feature.settings.testing.MainDispatcherExtension
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class ThemeStudioTest {
    @Test
    fun `hue math places 0 at top and runs clockwise`() {
        assertEquals(0f, HueMath.hueAt(0f, -10f), 0.01f)
        assertEquals(90f, HueMath.hueAt(10f, 0f), 0.01f)
        assertEquals(180f, HueMath.hueAt(0f, 10f), 0.01f)
        assertEquals(270f, HueMath.hueAt(-10f, 0f), 0.01f)
        val thumb = HueMath.thumbOffset(90f, 100f)
        assertEquals(100f, thumb.x, 0.01f)
        assertEquals(0f, thumb.y, 0.01f)
        assertEquals(0f, HueMath.snap(359.7f))
        assertEquals(350f, HueMath.normalize(-10f))
    }

    @Test
    fun `the drop nearest to the hue swells most, also across the top of the ring`() {
        val across = (0 until HueRing.DROPS).map { HueRing.swell(it, 352f) }
        assertEquals(23, across.indices.maxBy { across[it] })
        assertEquals(HueRing.swell(0, 7.5f), HueRing.swell(1, 7.5f), 1e-5f)
        assertEquals(0f, across[11], 1e-3f)
        assertEquals(0f, HueRing.swell(3, null))
    }

    @Test
    fun `view model writes every studio control through the repository`() = runTest {
        val dir = Files.createTempDirectory("theme").toFile()
        val repo = ThemePreferencesRepository(
            DataStoreFactory.create(ThemePreferencesSerializer, scope = backgroundScope) { File(dir, "theme.json") },
        )
        val vm = ThemeStudioViewModel(repo)
        vm.preferences.test {
            awaitItem()
            vm.setMode(ThemeMode.Dark)
            vm.setPalette(AetherPalette.Pistachio)
            vm.setPalette(AetherPalette.Pomegranate)
            vm.setAccentHue(200f)
            vm.setBubbleCornerRadius(12f)
            vm.setChatTextScale(1.3f)
            vm.setTactileSoundsEnabled(true)
            vm.setMeshWallpaper(FilmWallpaper.Lagoon)
            var prefs = awaitItem()
            while (prefs.meshWallpaper != FilmWallpaper.Lagoon) prefs = awaitItem()
            assertEquals(ThemeMode.Dark, prefs.mode)
            assertEquals(AetherPalette.Pistachio, prefs.darkPalette)
            assertEquals(AetherPalette.Pomegranate, prefs.lightPalette)
            assertEquals(200f, prefs.accentHue)
            assertEquals(12f, prefs.bubbleCornerRadiusDp)
            assertEquals(1.3f, prefs.chatTextScale)
            assertEquals(true, prefs.tactileSoundsEnabled)
            vm.reset()
            while (prefs.meshWallpaper != FilmWallpaper.Plain) prefs = awaitItem()
            assertEquals(ThemeMode.System, prefs.mode)
            assertEquals(false, prefs.tactileSoundsEnabled)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
