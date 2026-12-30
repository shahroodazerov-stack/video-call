package com.aether.feature.auth.onboarding

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private var started = 0

    private fun show() = rule.setContent {
        AetherTheme { OnboardingScreen(onGetStarted = { started++ }, animateBackground = false) }
    }

    @Test
    fun aNewCompanionCanChooseToLinkToAnExistingPhone() {
        var linking = 0
        rule.setContent {
            AetherTheme { OnboardingScreen(onGetStarted = { started++ }, animateBackground = false, onLinkDevice = { linking++ }) }
        }
        rule.onNodeWithTag(OnboardingTestTags.LINK_DEVICE).assertIsDisplayed().performClick()
        assertEquals(1, linking)
        assertEquals(0, started)
    }

    @Test
    fun skipGoesStraightToSignUpFromTheFirstPage() {
        show()
        rule.onNodeWithTag(OnboardingTestTags.title(OnboardingPage.Privacy)).assertIsDisplayed()
        rule.onNodeWithTag(OnboardingTestTags.SKIP).performClick()
        assertEquals(1, started)
    }

    @Test
    fun nextWalksThroughAllThreePagesThenGetStartedFinishes() {
        show()
        rule.onNodeWithText("بعدی").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(OnboardingTestTags.title(OnboardingPage.Speed)).assertIsDisplayed()
        rule.onNodeWithText("بعدی").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(OnboardingTestTags.title(OnboardingPage.Craft)).assertIsDisplayed()
        assertEquals(0, started)
        rule.onNodeWithText("آغاز به کار").performClick()
        assertEquals(1, started)
    }

    @Test
    fun swipingChangesPageAndTheIndicatorAnnouncesIt() {
        show()
        rule.onNodeWithTag(OnboardingTestTags.PAGER).performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithTag(OnboardingTestTags.title(OnboardingPage.Speed)).assertIsDisplayed()
        rule.onNodeWithTag(OnboardingTestTags.INDICATOR).assert(hasContentDescription("برگه 2 از 3"))
    }

    @Test
    fun everyPageUsesADistinctMeshPaletteDerivedFromTheTheme() {
        val colors = AetherColorSchemes.obsidianVelvet
        val meshes = OnboardingPage.entries.map { OnboardingMesh.colorsFor(it, colors) }
        meshes.forEach { assertEquals(4, it.size) }
        assertEquals(meshes.size, meshes.toSet().size)
    }

    @Test
    fun heroKintsugiOrbIsDisplayed() {
        show()
        rule.onNodeWithTag(OnboardingTestTags.HERO_ORB).assertIsDisplayed()
    }
}
