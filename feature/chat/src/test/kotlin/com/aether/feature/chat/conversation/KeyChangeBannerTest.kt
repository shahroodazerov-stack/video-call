package com.aether.feature.chat.conversation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.conversation.components.KeyChangeBanner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The held-sends banner names the contact and offers to compare or accept the new safety number. */
@RunWith(RobolectricTestRunner::class)
class KeyChangeBannerTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun acceptAndViewReachTheirActions() {
        val clicks = mutableListOf<String>()
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                KeyChangeBanner("Bob", onAccept = { clicks += "accept" }, onView = { clicks += "view" })
            }
        }
        rule.onNodeWithText("Bob's safety number changed").assertIsDisplayed()
        rule.onNodeWithTag("key-change-view").performClick()
        rule.onNodeWithTag("key-change-accept").performClick()
        assertEquals(listOf("view", "accept"), clicks)
    }
}
