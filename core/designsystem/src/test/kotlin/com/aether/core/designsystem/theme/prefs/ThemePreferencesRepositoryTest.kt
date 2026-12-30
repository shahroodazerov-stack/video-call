package com.aether.core.designsystem.theme.prefs

import androidx.datastore.core.DataStoreFactory
import app.cash.turbine.test
import com.aether.core.designsystem.theme.AetherPalette
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ThemePreferencesRepositoryTest {

    @TempDir
    lateinit var dir: File

    private fun TestScope.repository(name: String = "prefs.json") = ThemePreferencesRepository(
        DataStoreFactory.create(
            serializer = ThemePreferencesSerializer,
            scope = backgroundScope,
            produceFile = { File(dir, name) },
        ),
    )

    @Test
    fun `emits defaults then every update`() = runTest {
        val repo = repository()
        repo.preferences.test {
            assertEquals(ThemePreferences(), awaitItem())
            repo.setMode(ThemeMode.Dark)
            assertEquals(ThemeMode.Dark, awaitItem().mode)
            repo.setPalette(AetherPalette.AmoledPitch)
            assertEquals(AetherPalette.AmoledPitch, awaitItem().darkPalette)
            repo.setPalette(AetherPalette.SolarWarmth)
            assertEquals(AetherPalette.SolarWarmth, awaitItem().lightPalette)
            repo.setBubbleCornerRadius(100f)
            assertEquals(28f, awaitItem().bubbleCornerRadiusDp)
            repo.setAccentHue(400f)
            assertEquals(40f, awaitItem().accentHue)
            repo.setTactileSoundsEnabled(true)
            assertEquals(true, awaitItem().tactileSoundsEnabled)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `values persist to disk as json`() = runTest {
        val repo = repository("persist.json")
        repo.setWallpaperDim(0.5f)
        repo.setWallpaperBlur(0.25f)
        repo.setHapticsEnabled(false)
        repo.setTactileSoundsEnabled(true)
        val text = File(dir, "persist.json").readText()
        assertEquals(true, text.contains("\"wallpaperDim\":0.5"))
        assertEquals(true, text.contains("\"tactileSoundsEnabled\":true"))
        repo.reset()
        repo.preferences.test {
            assertEquals(ThemePreferences(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }
}
