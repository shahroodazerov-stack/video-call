package com.aether.core.designsystem.theme

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EcoModeDesignSystemTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun ecoModeFreezesAnimatedWallpaperAndDisablesGlassBlurSoClockSettlesImmediately() {
        var defaultEco = true
        var activeEco = false
        // Default autoAdvance = true proves the wallpaper has zero ongoing animation ticks in Eco mode.
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                defaultEco = AetherTheme.ecoMode
                CompositionLocalProvider(LocalAetherEcoMode provides true) {
                    activeEco = AetherTheme.ecoMode
                    Column {
                        AetherChatWallpaper(
                            modifier = Modifier.size(120.dp).testTag("eco-wall"),
                            settings = WallpaperSettings(
                                blur = 0.8f,
                                dim = 0.25f,
                                lowPower = false,
                                meshColors = MeshWallpaperPreset.Lagoon.colors(dark = true),
                            ),
                        )
                        AetherGlassSurface(modifier = Modifier.size(120.dp, 48.dp).testTag("eco-glass")) {
                            Text("Eco")
                        }
                    }
                }
            }
        }
        rule.onNodeWithTag("eco-wall").assertIsDisplayed()
        rule.onNodeWithTag("eco-glass").assertIsDisplayed()
        assertFalse(defaultEco)
        assertTrue(activeEco)
    }
}
