package com.aether.feature.chat.conversation

import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.conversation.components.ExpressionDrawer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The composer drawer switches between emoji and the sticker & GIF pane, and hides the tabs when there is no pane. */
@RunWith(RobolectricTestRunner::class)
class ExpressionDrawerTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun tabsSwitchBetweenEmojiAndStickers() {
        rule.setContent {
            AetherTheme {
                ExpressionDrawer(stickers = { Text("sticker grid") }) { Text("emoji grid") }
            }
        }
        rule.onNodeWithText("emoji grid").assertIsDisplayed()
        rule.onNodeWithTag("drawer-stickers").performClick()
        rule.onNodeWithText("sticker grid").assertIsDisplayed()
        rule.onNodeWithText("emoji grid").assertDoesNotExist()
        rule.onNodeWithTag("drawer-emoji").performClick()
        rule.onNodeWithText("emoji grid").assertIsDisplayed()
    }

    @Test
    fun withoutAStickerPaneOnlyEmojiShows() {
        rule.setContent {
            AetherTheme {
                ExpressionDrawer(stickers = null) { Text("emoji grid") }
            }
        }
        rule.onNodeWithText("emoji grid").assertIsDisplayed()
        rule.onNodeWithTag("drawer-stickers").assertDoesNotExist()
    }
}
