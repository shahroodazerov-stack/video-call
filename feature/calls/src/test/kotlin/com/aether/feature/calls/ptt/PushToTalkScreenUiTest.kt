package com.aether.feature.calls.ptt

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.calls.testing.reduceMotion
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PushToTalkScreenUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun calmMotion() = reduceMotion()

    private val events = mutableListOf<String>()

    private fun show(model: PttScreenModel) = rule.setContent {
        AetherTheme { PushToTalkScreen(model, onPress = { events += "press" }, onRelease = { events += "release" }, onBack = {}) }
    }

    @Test
    fun holdingTheButtonTalksAndLettingGoReleases() {
        show(PttScreenModel(PttPhase.IDLE))
        rule.onNodeWithText("خط آزاد است").assertIsDisplayed()
        rule.onNodeWithTag(PttTestTags.BUTTON).performTouchInput { down(center) }
        rule.waitForIdle()
        assertEquals(listOf("press"), events)
        rule.onNodeWithTag(PttTestTags.BUTTON).performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(listOf("press", "release"), events)
    }

    @Test
    fun accessibilityClickTogglesTalking() {
        show(PttScreenModel(PttPhase.LOCAL_TALKING))
        rule.onNodeWithTag(PttTestTags.BUTTON).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("release"), events)
    }

    @Test
    fun buttonIsInertWhileSomeoneElseTalks() {
        show(PttScreenModel(PttPhase.REMOTE_TALKING, talkerName = "Bea"))
        rule.onNodeWithText("Bea در حال صحبت است").assertIsDisplayed()
        rule.onNodeWithTag(PttTestTags.BUTTON).performTouchInput { down(center) }
        rule.onNodeWithTag(PttTestTags.BUTTON).performTouchInput { up() }
        assertEquals(emptyList<String>(), events)
    }
}
