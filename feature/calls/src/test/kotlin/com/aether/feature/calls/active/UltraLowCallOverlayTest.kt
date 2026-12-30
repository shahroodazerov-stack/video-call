package com.aether.feature.calls.active

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.ultralow.CallGear
import com.aether.core.webrtc.ultralow.VisualCallMode
import com.aether.feature.calls.testing.reduceMotion
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class UltraLowCallOverlayTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun calmMotion() = reduceMotion()

    @Test
    fun stealthEdgeOrbsAndSurroundingsTapDispatchActions() {
        val events = mutableListOf<String>()
        var sharpened: Pair<Float, Float>? = null
        val model = UltraLowCallUiModel(
            active = true,
            modePill = "محیط پیرامون",
            gear = CallGear.G3_TALKING_HEAD_OR_ROI,
            visualMode = VisualCallMode.SURROUNDINGS_ROI,
            synthesizedTtsEnabled = false,
            constantCadenceCover = false,
            captions = persistentListOf(
                UltraLowCaptionUi(seq = 1, fromRemote = true, text = "صدای شما واضح است", isRtl = true),
            ),
        )
        val actions = UltraLowCallActions(
            onSelectVisualMode = { events += "visual:${it.name}" },
            onToggleSynthesizedTts = { events += "tts:$it" },
            onToggleConstantCadence = { events += "cover:$it" },
            onSendRealitySnapshot = { events += "snapshot" },
            onTapToSharpen = { x, y -> sharpened = x to y },
        )

        rule.setContent { AetherTheme { UltraLowCallOverlay(model = model, actions = actions) } }

        rule.onNodeWithTag(UltraLowCallTestTags.MODE_PILL).assertIsDisplayed()
        rule.onNodeWithTag(UltraLowCallTestTags.CAPTIONS_CARD).assertIsDisplayed()
        rule.onNodeWithText("صدای شما واضح است").assertIsDisplayed()
        rule.onNodeWithTag(UltraLowCallTestTags.SURROUNDINGS_TAP).performTouchInput { click(center) }
        rule.onNodeWithTag(UltraLowCallTestTags.VISUAL_TOGGLE).performClick()
        rule.onNodeWithTag(UltraLowCallTestTags.SNAPSHOT_BTN).performClick()
        rule.onNodeWithTag(UltraLowCallTestTags.TTS_TOGGLE).performClick()
        rule.onNodeWithTag(UltraLowCallTestTags.COVER_TOGGLE).performClick()

        val tap = sharpened
        assertTrue(tap != null && tap.first in 0.2f..0.8f && tap.second in 0.2f..0.8f)
        assertEquals(listOf("visual:FACE_MESH", "snapshot", "tts:true", "cover:true"), events)
    }

    @Test
    fun modePillAndCaptionsRibbonStayHiddenWhenInactiveOrEmpty() {
        val model = UltraLowCallUiModel(
            active = true,
            modePill = "",
            gear = CallGear.G3_TALKING_HEAD_OR_ROI,
            visualMode = VisualCallMode.FACE_MESH,
            captions = persistentListOf(),
        )
        rule.setContent { AetherTheme { UltraLowCallOverlay(model = model, actions = UltraLowCallActions.NoOp) } }

        rule.onNodeWithTag(UltraLowCallTestTags.MODE_PILL).assertDoesNotExist()
        rule.onNodeWithTag(UltraLowCallTestTags.CAPTIONS_CARD).assertDoesNotExist()
        rule.onNodeWithTag(UltraLowCallTestTags.SURROUNDINGS_TAP).assertDoesNotExist()
    }
}
