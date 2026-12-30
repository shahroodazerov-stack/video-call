package com.aether.feature.settings.privacy

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.aether.core.common.links.SuspiciousLinkDetector
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.ui.SettingsTestTags
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LinkWarningUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun warningShowsRealDestinationAndReasons() {
        var opened = false
        rule.setContent {
            AetherTheme {
                LinkWarningDialog(
                    SuspiciousLinkDetector.assess("https://xn--pple-43d.com"),
                    onOpenAnyway = { opened = true },
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithText("باز می‌کند: xn--pple-43d.com").assertIsDisplayed()
        rule.onNodeWithText("نمایش داده‌شده به‌صورت: аpple.com").assertIsDisplayed()
        rule.onNodeWithTag(LINK_OPEN_ANYWAY_TAG).performClick()
        assertTrue(opened)
    }

    @Test
    fun checkLinkToolFlagsShortener() {
        rule.setContent {
            AetherTheme {
                PrivacyDashboardScreen(
                    state = PrivacyUiState(loading = false),
                    onBack = {},
                    actions = PrivacyActions({ _, _ -> }, { _, _ -> }, {}, {}, {}),
                )
            }
        }
        rule.onNodeWithTag(SettingsTestTags.LIST).performScrollToNode(hasTestTag(PrivacyTestTags.CHECK_LINK))
        rule.onNodeWithTag(PrivacyTestTags.CHECK_LINK).performClick()
        rule.onNodeWithTag(PrivacyTestTags.LINK_INPUT).performTextInput("bit.ly/abc")
        rule.onNodeWithTag(PrivacyTestTags.LINK_CHECK_ACTION).performClick()
        rule.onNodeWithTag(LINK_WARNING_TAG).assertIsDisplayed()
        rule.onNodeWithText("کوتاه‌کننده پیوند مقصد پایانی را پنهان کرده است.").assertIsDisplayed()
    }
}
