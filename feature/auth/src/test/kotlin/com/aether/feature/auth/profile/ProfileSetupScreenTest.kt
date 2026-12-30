package com.aether.feature.auth.profile

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.testing.ProfileSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileSetupScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: ProfileSetupUiState) =
        rule.setContent { AetherTheme { ProfileSetupScreen(state, ProfileSamples.actions(log)) } }

    @Test
    fun fieldsForwardEdits() {
        show(ProfileSamples.empty)
        rule.onNodeWithTag(ProfileSetupTestTags.NAME).performTextInput("Ada")
        rule.onNodeWithTag(ProfileSetupTestTags.USERNAME).performTextInput("ada")
        rule.onNodeWithTag(ProfileSetupTestTags.ABOUT).performTextInput("Hi")
        assertEquals(listOf("name:Ada", "username:ada", "about:Hi"), log.filterNot { it.endsWith(":") })
        rule.onNodeWithTag(ProfileSetupTestTags.CONTINUE).assertIsNotEnabled()
    }

    @Test
    fun usernameStatusIsSpelledOut() {
        show(ProfileSamples.form)
        rule.onNodeWithText("شناسه \u2066@ada\u2069 در دسترس است").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag(ProfileSetupTestTags.CONTINUE).performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("save"), log)
    }

    @Test
    fun aTakenHandleBlocksContinue() {
        show(ProfileSamples.taken)
        rule.onNodeWithText("شناسه \u2066@taken_name\u2069 پیش‌تر گرفته شده است").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag(ProfileSetupTestTags.CONTINUE).assertIsNotEnabled()
    }

    @Test
    fun photoActions() {
        show(ProfileSamples.withAvatar())
        rule.onNodeWithTag(ProfileSetupTestTags.AVATAR).performClick()
        rule.onNodeWithTag(ProfileSetupTestTags.CHOOSE_PHOTO).performClick()
        rule.onNodeWithTag(ProfileSetupTestTags.TAKE_PHOTO).performClick()
        rule.onNodeWithTag(ProfileSetupTestTags.REMOVE_PHOTO).performClick()
        assertEquals(listOf("choose", "choose", "take", "remove"), log)
    }

    @Test
    fun removeIsHiddenWithoutANewPhoto() {
        show(ProfileSamples.form)
        rule.onNodeWithTag(ProfileSetupTestTags.REMOVE_PHOTO).assertDoesNotExist()
    }

    @Test
    fun studioShowsLivePreviewAndForwardsGestures() {
        show(ProfileSamples.studio())
        rule.onNodeWithTag(ProfileSetupTestTags.STUDIO).assertIsDisplayed()
        rule.onNodeWithTag(ProfileSetupTestTags.STUDIO_PREVIEW).assertIsDisplayed()
        rule.onNodeWithTag(ProfileSetupTestTags.STUDIO_VIEWPORT).performTouchInput { swipeLeft() }
        assertTrue(log.any { it.startsWith("gesture:") })
        val pan = log.first { it.startsWith("gesture:") }.removePrefix("gesture:").split(",")[0].toFloat()
        assertTrue("pan is normalized to the viewport", pan < 0f && pan > -1f)
        rule.onNodeWithTag(ProfileSetupTestTags.STUDIO_USE).performClick()
        rule.onNodeWithTag(ProfileSetupTestTags.STUDIO_CANCEL).performClick()
        assertTrue(log.containsAll(listOf("use", "cancel")))
    }

    @Test
    fun editingFromSettingsHasBackAndSave() {
        var back = 0
        rule.setContent { AetherTheme { ProfileSetupScreen(ProfileSamples.form, ProfileSamples.actions(log), onBack = { back++ }) } }
        rule.onNodeWithText("ویرایش نمایه").assertIsDisplayed()
        rule.onNodeWithTag(ProfileSetupTestTags.BACK).performClick()
        assertEquals(1, back)
        rule.onNodeWithText("ذخیره").performScrollTo().assertIsDisplayed()
    }
}
