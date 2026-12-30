package com.aether.feature.calls.permission

import android.app.Application
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.theme.AetherTheme
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FullScreenCallsTest {
    @get:Rule
    val rule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun allow(allowed: Boolean) {
        mockkObject(FullScreenCalls)
        every { FullScreenCalls.allowed(any()) } returns allowed
    }

    @After
    fun tearDown() = unmockkObject(FullScreenCalls)

    @Test
    fun theCardLeadsToTheSettingWhileCallsMayNotCoverTheLockScreen() {
        allow(false)
        rule.setContent { AetherTheme { FullScreenCallsCard() } }
        rule.onNodeWithTag(FULL_SCREEN_CARD_TAG).assertIsDisplayed()
        rule.onNodeWithText("باز کردن تنظیمات").performClick()
        assertEquals(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun nothingIsAskedWhenCallsAlreadyMay() {
        allow(true)
        var asked = false
        rule.setContent {
            AetherTheme {
                FullScreenCallsCard()
                FullScreenCallsPrompt(ask = true) { asked = true }
            }
        }
        rule.onNodeWithTag(FULL_SCREEN_CARD_TAG).assertDoesNotExist()
        assertTrue(!asked)
    }

    @Test
    fun thePromptIsRecordedAndCanBePutOff() {
        allow(false)
        var asked = 0
        rule.setContent { AetherTheme { FullScreenCallsPrompt(ask = true) { asked++ } } }
        rule.onNodeWithText("فعلاً نه").performClick()
        rule.onNodeWithText("فعلاً نه").assertDoesNotExist()
        assertEquals(1, asked)
    }
}
