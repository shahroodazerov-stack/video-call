package com.aether.core.designsystem.controls

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.BubbleGeometry
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.bubble.ReplyQuote
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.status.AetherNetworkStatusPill
import com.aether.core.designsystem.status.NetworkPillStatus
import com.aether.core.designsystem.status.NetworkPillUiState
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherEcoMode
import org.junit.Assert.assertEquals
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
class AetherControlsTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun ceramicCardSupportsStaticElevatedAndClickableModes() {
        var clicks = 0
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AetherCeramicCard(modifier = Modifier.testTag("static-card")) {
                        Text("کارت سرامیکی", modifier = Modifier.padding(12.dp))
                    }
                    AetherCeramicCard(
                        modifier = Modifier.testTag("click-card"),
                        elevated = true,
                        onClick = { clicks++ },
                    ) {
                        Text("کارت برجسته", modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }
        rule.onNodeWithTag("static-card").assertIsDisplayed()
        rule.onNodeWithTag("click-card").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun crystalAndSecondaryButtonsHandleClicksDisabledAndLoadingStates() {
        var primaryClicks = 0
        var secondaryClicks = 0
        var loading by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(LocalAetherEcoMode provides true) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AetherCrystalButton(
                            text = "ارسال",
                            onClick = { primaryClicks++ },
                            enabled = enabled,
                            loading = loading,
                            leadingIcon = {
                                Icon(AetherIcons.vector(AetherIcon.LockShield, AetherIconSize.Compact), contentDescription = null)
                            },
                            modifier = Modifier.testTag("primary-btn"),
                        )
                        AetherSecondaryCeramicButton(
                            text = "انصراف",
                            onClick = { secondaryClicks++ },
                            enabled = enabled,
                            leadingIcon = {
                                Icon(AetherIcons.vector(AetherIcon.Reply, AetherIconSize.Compact), contentDescription = null)
                            },
                            modifier = Modifier.testTag("secondary-btn"),
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag("primary-btn").assertIsEnabled().performClick()
        rule.onNodeWithTag("secondary-btn").assertIsEnabled().performClick()
        rule.runOnIdle {
            assertEquals(1, primaryClicks)
            assertEquals(1, secondaryClicks)
        }

        loading = true
        rule.waitForIdle()
        rule.onNodeWithTag("primary-btn").assertIsNotEnabled().performClick()
        rule.runOnIdle { assertEquals(1, primaryClicks) }

        loading = false
        enabled = false
        rule.waitForIdle()
        rule.onNodeWithTag("primary-btn").assertIsNotEnabled()
        rule.onNodeWithTag("secondary-btn").assertIsNotEnabled()
    }

    @Test
    fun orbButtonRendersAllFourStylesActiveAndDisabledStates() {
        val clicked = mutableListOf<OrbStyle>()
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OrbStyle.entries.forEach { style ->
                            AetherOrbButton(
                                onClick = { clicked += style },
                                contentDescription = "orb-${style.name}",
                                style = style,
                                active = style == OrbStyle.TurquoiseCrystal,
                                haptic = if (style == OrbStyle.RubyDanger) HapticEvent.CallRubyEnd else HapticEvent.CeramicTap,
                            ) {
                                Icon(AetherIcons.vector(AetherIcon.Mic, AetherIconSize.Compact), contentDescription = null)
                            }
                        }
                    }
                    AetherOrbButton(
                        onClick = { clicked += OrbStyle.SmokedGlass },
                        contentDescription = "orb-disabled",
                        style = OrbStyle.SmokedGlass,
                        enabled = false,
                    ) {
                        Icon(AetherIcons.vector(AetherIcon.MicOff, AetherIconSize.Compact), contentDescription = null)
                    }
                }
            }
        }
        OrbStyle.entries.forEach { style ->
            val node = rule.onNodeWithContentDescription("orb-${style.name}")
            node.assertIsDisplayed()
            if (style == OrbStyle.TurquoiseCrystal) node.assertIsSelected()
            node.performClick()
        }
        rule.onNodeWithContentDescription("orb-disabled").assertIsNotEnabled()
        rule.runOnIdle { assertEquals(OrbStyle.entries, clicked) }

        val scheme = AetherColorSchemes.obsidianVelvet
        assertEquals(TactileSound.CrystalPop, OrbStyleMath.soundFor(OrbStyle.TurquoiseCrystal))
        assertEquals(TactileSound.SoftChime, OrbStyleMath.soundFor(OrbStyle.BrushedGold))
        assertEquals(TactileSound.CeramicClick, OrbStyleMath.soundFor(OrbStyle.SmokedGlass))
        assertEquals(TactileSound.CeramicClick, OrbStyleMath.soundFor(OrbStyle.RubyDanger))
        OrbStyle.entries.forEach { style ->
            assertTrue(OrbStyleMath.resolve(style, active = true, enabled = true, colors = scheme).glowAlpha > 0f)
            assertEquals(0f, OrbStyleMath.resolve(style, active = false, enabled = false, colors = scheme).glowAlpha, 1e-5f)
        }
    }

    @Test
    fun crystalSwitchTogglesStateWithSwitchSemanticsAndRespectsDisabled() {
        var checked by mutableStateOf(false)
        var disabledClicks = 0
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AetherCrystalSwitch(
                        checked = checked,
                        onCheckedChange = { checked = it },
                        modifier = Modifier.testTag("switch-active"),
                    )
                    AetherCrystalSwitch(
                        checked = true,
                        onCheckedChange = { disabledClicks++ },
                        enabled = false,
                        modifier = Modifier.testTag("switch-disabled"),
                    )
                }
            }
        }
        val activeSwitch = rule.onNodeWithTag("switch-active")
        activeSwitch.assertIsOff().performClick()
        activeSwitch.assertIsOn().performClick()
        activeSwitch.assertIsOff()

        rule.onNodeWithTag("switch-disabled").assertIsOn().assertIsNotEnabled().performClick()
        rule.runOnIdle { assertEquals(0, disabledClicks) }
    }

    @Test
    fun crystalSliderSupportsTapDragAccessibilitySetProgressAndSteps() {
        var sliderValue by mutableFloatStateOf(12f)
        var finishedCount = 0
        var disabledChanges = 0
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                Column(Modifier.width(280.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AetherCrystalSlider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        valueRange = 8f..24f,
                        steps = 3,
                        onValueChangeFinished = { finishedCount++ },
                        modifier = Modifier.fillMaxWidth().testTag("slider-stepped"),
                    )
                    AetherCrystalSlider(
                        value = 0.5f,
                        onValueChange = { disabledChanges++ },
                        enabled = false,
                        modifier = Modifier.fillMaxWidth().testTag("slider-disabled"),
                    )
                }
            }
        }
        val slider = rule.onNodeWithTag("slider-stepped")
        slider.assertIsDisplayed()
        slider.performTouchInput { click(center) }
        rule.runOnIdle {
            assertEquals(16f, sliderValue, 0.5f)
            assertEquals(1, finishedCount)
        }
        slider.performTouchInput { swipeRight(startX = left + 8f, endX = right - 8f) }
        rule.runOnIdle {
            assertEquals(24f, sliderValue, 0.5f)
            assertEquals(2, finishedCount)
        }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(8f) }
        rule.runOnIdle {
            assertEquals(8f, sliderValue, 0.01f)
            assertEquals(3, finishedCount)
        }

        rule.onNodeWithTag("slider-disabled").assertIsNotEnabled()
        rule.runOnIdle { assertEquals(0, disabledChanges) }
    }

    @Test
    fun crystalSliderMathHandlesRangesStepsRtlAndEdgeCases() {
        assertEquals(0.5f, CrystalSliderMath.valueToFraction(15f, 10f..20f), 1e-5f)
        assertEquals(0f, CrystalSliderMath.valueToFraction(Float.NaN, 0f..1f), 1e-5f)
        assertEquals(0f, CrystalSliderMath.valueToFraction(5f, 5f..5f), 1e-5f)
        assertEquals(16f, CrystalSliderMath.fractionToValue(0.49f, 8f..24f, steps = 3), 1e-4f)
        assertEquals(8f, CrystalSliderMath.fractionToValue(Float.NaN, 8f..24f, steps = 3), 1e-4f)
        assertEquals(0.5f, CrystalSliderMath.fractionForX(100f, 200f, 10f, rtl = false), 1e-5f)
        assertEquals(0f, CrystalSliderMath.fractionForX(190f, 200f, 10f, rtl = true), 1e-5f)
        assertEquals(1f, CrystalSliderMath.fractionForX(10f, 200f, 10f, rtl = true), 1e-5f)
        assertEquals(2, CrystalSliderMath.detentBucket(0.5f, steps = 3))
        assertEquals(6, CrystalSliderMath.detentBucket(0.5f, steps = 0))
    }

    @Test
    fun upgradedPrimitivesRenderInLightHighContrastAndRtlModes() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalAetherHighContrast provides true,
            ) {
                AetherTheme(palette = AetherPalette.PorcelainStudio) {
                    var sw by remember { mutableStateOf(true) }
                    Column(Modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AetherMessageBubble(
                            model = MessageBubbleUiModel(
                                id = "m1",
                                text = "بلور فیروزه‌ای تراش‌خورده",
                                isOutgoing = true,
                                timestamp = "۱۲:۳۰",
                                position = ClusterPosition.Single,
                                tickStatus = MessageTickStatus.Read,
                                replyQuote = ReplyQuote("سارا", "سلام"),
                            ),
                            geometry = BubbleGeometry(outerRadius = 10.dp),
                            onLongPress = {},
                        )
                        AetherMessageBubble(
                            model = MessageBubbleUiModel(
                                id = "m2",
                                text = "سرامیک تراش‌خورده",
                                isOutgoing = false,
                                timestamp = "۱۲:۳۱",
                                position = ClusterPosition.Single,
                            ),
                            geometry = BubbleGeometry(outerRadius = 24.dp),
                            onLongPress = {},
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AetherAvatar(
                                AvatarUiModel("u1", "سارا رضایی", imageUrl = null, isOnline = true, story = StoryRingState.Unseen),
                                size = 48.dp,
                            )
                            AetherAvatar(
                                AvatarUiModel("u2", "آرش", imageUrl = "https://example.invalid/a.jpg", story = StoryRingState.Seen),
                                size = 48.dp,
                            )
                            AetherAvatar(
                                AvatarUiModel("u3", "مریم", imageUrl = null, story = StoryRingState.CloseFriends),
                                size = 48.dp,
                            )
                        }
                        AetherGlassSurface(modifier = Modifier.fillMaxWidth().testTag("light-glass")) {
                            Text("شیشه مات", modifier = Modifier.padding(10.dp))
                        }
                        AetherCrystalButton(text = "در حال پردازش", onClick = {}, loading = true)
                        AetherNetworkStatusPill(NetworkPillUiState(NetworkPillStatus.Connecting))
                        AetherCrystalSwitch(checked = sw, onCheckedChange = { sw = it }, modifier = Modifier.testTag("rtl-switch"))
                        AetherCrystalSlider(value = 0.6f, onValueChange = {}, modifier = Modifier.testTag("rtl-slider"))
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(400L)
        rule.onNodeWithText("بلور فیروزه‌ای تراش‌خورده").assertIsDisplayed()
        rule.onNodeWithText("سرامیک تراش‌خورده").assertIsDisplayed()
        rule.onNodeWithTag("light-glass").assertIsDisplayed()
        rule.onNodeWithTag("rtl-switch").assertIsOn()
        rule.onNodeWithTag("rtl-slider").assertIsDisplayed()
    }

    @Test
    fun crystalSwitchSliderAndOrbButtonsRenderAcrossStatesAndEcoMode() {
        var eco by mutableStateOf(false)
        var highContrast by mutableStateOf(false)
        var checked by mutableStateOf(true)
        var sliderVal by mutableFloatStateOf(0.55f)
        var hostView: View? = null
        rule.mainClock.autoAdvance = false
        rule.setContent {
            hostView = LocalView.current
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(
                    LocalAetherEcoMode provides eco,
                    LocalAetherHighContrast provides highContrast,
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AetherCrystalSwitch(checked = checked, onCheckedChange = { checked = it })
                        AetherCrystalSwitch(checked = !checked, onCheckedChange = {}, enabled = false)
                        AetherCrystalSlider(value = sliderVal, onValueChange = { sliderVal = it }, steps = 4)
                        AetherCrystalSlider(value = 0.25f, onValueChange = {}, enabled = false)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OrbStyle.entries.forEach { style ->
                                AetherOrbButton(
                                    onClick = {},
                                    contentDescription = style.name,
                                    style = style,
                                    active = style == OrbStyle.TurquoiseCrystal,
                                ) {
                                    Text("•")
                                }
                            }
                        }
                        AetherCeramicCard(onClick = {}, elevated = true) { Text("سرامیک") }
                        AetherCrystalButton(text = "تایید", onClick = {})
                        AetherSecondaryCeramicButton(text = "انصراف", onClick = {})
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(250L)
        assertDrawnToBitmap(hostView)

        checked = false
        highContrast = true
        sliderVal = 0.9f
        rule.mainClock.advanceTimeBy(250L)
        assertDrawnToBitmap(hostView)

        eco = true
        rule.mainClock.advanceTimeBy(250L)
        assertDrawnToBitmap(hostView)
    }

    private fun assertDrawnToBitmap(view: View?) {
        rule.runOnUiThread {
            val target = checkNotNull(view)
            val bitmap = Bitmap.createBitmap(
                target.width.coerceAtLeast(1),
                target.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            target.draw(Canvas(bitmap))
            assertTrue(bitmap.width > 0 && bitmap.height > 0)
            bitmap.recycle()
        }
    }
}
