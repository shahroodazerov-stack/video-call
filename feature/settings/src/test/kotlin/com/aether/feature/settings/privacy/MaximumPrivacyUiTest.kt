package com.aether.feature.settings.privacy

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.ui.SettingsTestTags
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MaximumPrivacyUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun turningItOnAsksFirst() {
        val confirmed = mutableListOf<Boolean>()
        rule.setContent {
            AetherTheme {
                PrivacyDashboardScreen(
                    state = PrivacyUiState(loading = false),
                    onBack = {},
                    actions = PrivacyActions({ _, _ -> }, { _, _ -> }, {}, {}, {}),
                    maximumPrivacy = MaximumPrivacyUi(on = false, onConfirmed = { confirmed += it }),
                )
            }
        }
        rule.onNodeWithTag(SettingsTestTags.LIST).performScrollToNode(hasTestTag(PrivacyTestTags.MAXIMUM))
        rule.onNodeWithTag(PrivacyTestTags.MAXIMUM).assertIsOff().performClick()
        assertEquals(emptyList<Boolean>(), confirmed)
        rule.onNodeWithTag(PrivacyTestTags.MAXIMUM_CONFIRM).performClick()
        assertEquals(listOf(true), confirmed)
    }
}
