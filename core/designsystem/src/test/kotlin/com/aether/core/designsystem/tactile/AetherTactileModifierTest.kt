package com.aether.core.designsystem.tactile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.haptics.LocalAetherHaptics
import com.aether.core.designsystem.motion.AetherMotionScheme
import com.aether.core.designsystem.motion.LocalAetherMotion
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherEcoMode
import org.junit.Assert.assertEquals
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
class AetherTactileModifierTest {

    @get:Rule
    val rule = createComposeRule()

    private class RecordingHaptics : AetherHaptics {
        val events = mutableListOf<HapticEvent>()
        override fun perform(event: HapticEvent) {
            events += event
        }
        override fun cancel() = Unit
    }

    private class RecordingSoundEffects : AetherSoundEffects {
        val sounds = mutableListOf<TactileSound>()
        override fun play(sound: TactileSound) {
            sounds += sound
        }
        override fun release() = Unit
    }

    @Test
    fun cleanTapTriggersHapticsSoundFeedbackAndNeverStealsClickable() {
        val haptics = RecordingHaptics()
        val soundEffects = RecordingSoundEffects()
        var clicks = 0
        var feedbacks = 0
        val spec = TactilePressSpec(
            hapticEvent = HapticEvent.CrystalSendPop,
            sound = TactileSound.CrystalPop,
        )

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(
                    LocalAetherHaptics provides haptics,
                    LocalAetherSoundEffects provides soundEffects,
                ) {
                    Box(
                        modifier = Modifier
                            .size(160.dp, 64.dp)
                            .testTag("tactile-btn")
                            .aetherTactilePress(
                                spec = spec,
                                causticColor = Color(0xFF1CB8B8),
                                onPressFeedback = { feedbacks++ },
                            )
                            .clickable { clicks++ },
                    )
                }
            }
        }

        rule.onNodeWithTag("tactile-btn").assertIsDisplayed().performClick()
        rule.waitForIdle()

        assertEquals(1, clicks)
        assertEquals(1, feedbacks)
        assertEquals(listOf(HapticEvent.CrystalSendPop), haptics.events)
        assertEquals(listOf(TactileSound.CrystalPop), soundEffects.sounds)
    }

    @Test
    fun dragBeyondTouchSlopCancelsPressWithoutFiringFeedback() {
        val haptics = RecordingHaptics()
        val soundEffects = RecordingSoundEffects()
        var feedbacks = 0

        rule.setContent {
            AetherTheme(palette = AetherPalette.PorcelainStudio) {
                CompositionLocalProvider(
                    LocalAetherHaptics provides haptics,
                    LocalAetherSoundEffects provides soundEffects,
                ) {
                    Box(
                        modifier = Modifier
                            .size(200.dp, 80.dp)
                            .testTag("scroll-card")
                            .aetherTactilePress(onPressFeedback = { feedbacks++ }),
                    )
                }
            }
        }

        rule.onNodeWithTag("scroll-card").performTouchInput { swipeRight(startX = left + 4f, endX = right - 4f) }
        rule.waitForIdle()

        assertEquals(0, feedbacks)
        assertTrue(haptics.events.isEmpty())
        assertTrue(soundEffects.sounds.isEmpty())
    }

    @Test
    fun subtleMoveWithinSlopStillCompletesCleanTap() {
        val haptics = RecordingHaptics()
        val soundEffects = RecordingSoundEffects()
        var feedbacks = 0

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(
                    LocalAetherHaptics provides haptics,
                    LocalAetherSoundEffects provides soundEffects,
                ) {
                    Box(
                        modifier = Modifier
                            .size(160.dp, 80.dp)
                            .testTag("tilt-card")
                            .aetherTactilePress(onPressFeedback = { feedbacks++ }),
                    )
                }
            }
        }

        rule.onNodeWithTag("tilt-card").performTouchInput {
            down(center)
            moveBy(Offset(2f, 1f))
            up()
        }
        rule.waitForIdle()

        assertEquals(1, feedbacks)
        assertEquals(listOf(HapticEvent.CeramicTap), haptics.events)
        assertEquals(listOf(TactileSound.CeramicClick), soundEffects.sounds)
    }

    @Test
    fun disabledModifierFiresZeroFeedback() {
        val haptics = RecordingHaptics()
        val soundEffects = RecordingSoundEffects()
        var feedbacks = 0

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(
                    LocalAetherHaptics provides haptics,
                    LocalAetherSoundEffects provides soundEffects,
                ) {
                    Box(
                        modifier = Modifier
                            .size(120.dp, 48.dp)
                            .testTag("disabled-card")
                            .aetherTactilePress(enabled = false, onPressFeedback = { feedbacks++ }),
                    )
                }
            }
        }

        rule.onNodeWithTag("disabled-card").performTouchInput { click(center) }
        rule.waitForIdle()

        assertEquals(0, feedbacks)
        assertTrue(haptics.events.isEmpty())
        assertTrue(soundEffects.sounds.isEmpty())
    }

    @Test
    fun ecoModeAndReducedMotionBypass3dLayersWhilePreservingTapFeedback() {
        val haptics = RecordingHaptics()
        val soundEffects = RecordingSoundEffects()
        var eco by mutableStateOf(true)
        var motionScale by mutableStateOf(1f)

        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(
                    LocalAetherEcoMode provides eco,
                    LocalAetherMotion provides AetherMotionScheme(motionScale),
                    LocalAetherHaptics provides haptics,
                    LocalAetherSoundEffects provides soundEffects,
                ) {
                    Box(
                        modifier = Modifier
                            .size(120.dp, 48.dp)
                            .testTag("eco-card")
                            .aetherTactilePress(),
                    )
                }
            }
        }

        rule.onNodeWithTag("eco-card").performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(1, haptics.events.size)

        eco = false
        motionScale = 0f
        rule.waitForIdle()

        rule.onNodeWithTag("eco-card").performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(2, haptics.events.size)
        assertEquals(2, soundEffects.sounds.size)
    }

    @Test
    fun rememberAetherSoundEffectsCreatesAndReleasesSafelyUnderRobolectric() {
        var enabled by mutableStateOf(false)
        var current: AetherSoundEffects? = null
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet, tactileSoundsEnabled = enabled) {
                current = AetherTheme.soundEffects
            }
        }
        assertSame(NoOpAetherSoundEffects, current)

        enabled = true
        rule.waitForIdle()
        assertTrue(current is AndroidAetherSoundEffects)
        current?.play(TactileSound.DetentTick)

        enabled = false
        rule.waitForIdle()
        assertSame(NoOpAetherSoundEffects, current)
    }
}
