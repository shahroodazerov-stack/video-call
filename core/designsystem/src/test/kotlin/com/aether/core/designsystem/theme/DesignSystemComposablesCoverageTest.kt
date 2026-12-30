package com.aether.core.designsystem.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.AetherVoiceRecorderWaveform
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
class DesignSystemComposablesCoverageTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun chatThemeOverrideRethemesOnlyWhenNonEmpty() {
        var override by mutableStateOf(ChatThemeOverride())
        var seenColors: AetherColorScheme? = null
        var seenWallpaper: WallpaperSettings? = null
        rule.setContent {
            AetherTheme(palette = AetherPalette.PorcelainStudio) {
                AetherChatThemeOverride(override) {
                    seenColors = LocalAetherColors.current
                    seenWallpaper = LocalAetherWallpaper.current
                }
            }
        }
        rule.runOnIdle {
            assertEquals(AetherPalette.PorcelainStudio, seenColors?.palette)
            assertNull(seenWallpaper?.meshColors)
        }

        override = ChatThemeOverride(palette = AetherPalette.AmoledPitch, wallpaper = MeshWallpaperPreset.Aurora)
        rule.runOnIdle {
            assertEquals(AetherPalette.AmoledPitch, seenColors?.palette)
            assertEquals(MeshWallpaperPreset.Aurora.colors(dark = true), seenWallpaper?.meshColors)
        }

        override = ChatThemeOverride(palette = AetherPalette.AmoledPitch)
        rule.runOnIdle { assertNull(seenWallpaper?.meshColors) }

        val base = AetherColorSchemes.forPalette(AetherPalette.PorcelainStudio)
        override = ChatThemeOverride(outgoingStart = Color.Red, outgoingEnd = Color.Blue)
        rule.runOnIdle {
            assertEquals(AetherPalette.PorcelainStudio, seenColors?.palette)
            assertNotEquals(base.outgoingBubbleStart, seenColors?.outgoingBubbleStart)
        }
    }

    @Test
    fun chatWallpaperRendersWithBlurDimAndPresetMesh() {
        var settings by mutableStateOf(WallpaperSettings())
        // The mesh animates indefinitely; drive the frame clock by hand so Compose can go idle.
        rule.mainClock.autoAdvance = false
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                AetherChatWallpaper(Modifier.size(120.dp).testTag("wall"), settings = settings)
            }
        }
        rule.onNodeWithTag("wall").assertIsDisplayed()
        settings = WallpaperSettings(blur = 0.5f, dim = 0.3f, meshColors = MeshWallpaperPreset.Lagoon.colors(dark = true))
        rule.mainClock.advanceTimeBy(FRAME_MS)
        rule.onNodeWithTag("wall").assertIsDisplayed()
        settings = WallpaperSettings(lowPower = true)
        rule.mainClock.advanceTimeBy(FRAME_MS)
        rule.onNodeWithTag("wall").assertIsDisplayed()
    }

    @Test
    fun audioScrubberSeeksByTapDragAndAccessibilityAndCyclesSpeed() {
        val seeks = mutableListOf<Float>()
        var speed by mutableStateOf(PlaybackSpeed.Normal)
        var playing by mutableStateOf(false)
        var progress by mutableFloatStateOf(0.25f)
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Box(Modifier.width(300.dp)) {
                    AetherAudioScrubber(
                        samples = persistentListOf(0.1f, 0.6f, 0.9f, 0.3f, 0.5f),
                        progress = progress,
                        isPlaying = playing,
                        speed = speed,
                        durationLabel = "0:42",
                        onPlayPause = { playing = !playing },
                        onSeek = { seeks += it },
                        onSpeedChange = { speed = it },
                        isOutgoing = playing,
                    )
                }
            }
        }
        rule.onNodeWithText("0:42").assertIsDisplayed()
        rule.onNodeWithContentDescription("پخش پیام صوتی").performClick()
        rule.onNodeWithContentDescription("توقف پیام صوتی").assertIsDisplayed()
        rule.onNodeWithContentDescription("سرعت پخش 1×").performClick()
        rule.runOnIdle { assertEquals(PlaybackSpeed.Fast, speed) }

        val track = rule.onNodeWithContentDescription("موقعیت پخش پیام صوتی")
        track.performTouchInput { click(center) }
        rule.runOnIdle { assertEquals(1, seeks.size) }
        track.performTouchInput { swipeRight(startX = left + 2f, endX = right - 2f) }
        rule.runOnIdle {
            assertEquals(2, seeks.size)
            assertTrue(seeks.last() > 0.9f)
        }
        track.performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        rule.runOnIdle { assertEquals(1f, seeks.last()) }
        progress = 0.8f
        rule.waitForIdle()
        track.assertIsDisplayed()
    }

    @Test
    fun voiceRecorderWaveformDrawsLiveAmplitudes() {
        var amplitudes by mutableStateOf(persistentListOf(0.2f, 0.4f))
        rule.setContent {
            AetherTheme(palette = AetherPalette.PorcelainStudio) {
                AetherVoiceRecorderWaveform(amplitudes, Modifier.size(200.dp, 40.dp).testTag("rec"))
            }
        }
        rule.onNodeWithTag("rec").assertIsDisplayed()
        amplitudes = persistentListOf(0.2f, 0.4f, 0.9f, 0.7f)
        rule.waitForIdle()
        rule.onNodeWithTag("rec").assertIsDisplayed()
    }

    @Test
    fun namedIconAccessorsAreCachedVectors() {
        val named = listOf(
            AetherIcons.TickQueued, AetherIcons.TickSent, AetherIcons.TickDelivered, AetherIcons.TickRead,
            AetherIcons.LockShield, AetherIcons.Network2G, AetherIcons.Network3G, AetherIcons.Network4G, AetherIcons.Wifi,
            AetherIcons.CallAccept, AetherIcons.CallDecline, AetherIcons.Mic, AetherIcons.MicOff, AetherIcons.Speaker,
            AetherIcons.VideoOn, AetherIcons.VideoOff, AetherIcons.FlipCamera, AetherIcons.ScreenShare, AetherIcons.Crop,
            AetherIcons.Rotate, AetherIcons.Draw, AetherIcons.Text, AetherIcons.Sticker, AetherIcons.Filter,
            AetherIcons.Adjust, AetherIcons.Undo,
        )
        assertEquals(named.size, named.map { it.name }.toSet().size)
        assertTrue(named.first().name.endsWith(".Compact"))
        assertTrue(named.last().name.endsWith(".Regular"))
        assertSame(AetherIcons.Undo, AetherIcons.Undo)
    }

    private companion object {
        const val FRAME_MS = 32L
    }
}
