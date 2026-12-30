package com.aether.core.designsystem.adaptive

import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherListDetailTest {

    @get:Rule
    val rule = createComposeRule()

    private fun setContent() = rule.setContent {
        AetherTheme {
            AetherListDetail<String>(
                listPane = { onSelect -> Text("Chat with Maya", Modifier.clickable { onSelect("maya") }) },
                detailPane = { id -> Text("Conversation $id") },
            )
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun phoneShowsListThenNavigatesToDetail() {
        setContent()
        rule.onNodeWithText("Chat with Maya").assertExists()
        rule.onNodeWithText("یک گفتگو انتخاب کنید").assertDoesNotExist()
        rule.onNodeWithText("Chat with Maya").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Conversation maya").assertExists()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun tabletShowsListAndDetailSideBySide() {
        setContent()
        rule.onNodeWithText("Chat with Maya").assertExists()
        rule.onNodeWithText("یک گفتگو انتخاب کنید").assertExists()
        rule.onNodeWithText("Chat with Maya").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Chat with Maya").assertExists()
        rule.onNodeWithText("Conversation maya").assertExists()
    }
}
