package com.aether.app.platform

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.app.platform.picker.ChatPickerScreen
import com.aether.app.platform.picker.ChatPickerState
import com.aether.app.platform.picker.ChatPickerTags
import com.aether.app.platform.picker.PickerChat
import com.aether.app.platform.picker.SharePreview
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatPickerScreenTest {
    val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ComposeHostActivityRule()).around(compose)

    private val chats = persistentListOf(PickerChat("c1", "Ada", isGroup = false), PickerChat("c2", "Climbers", isGroup = true))

    @Test
    fun shareModeShowsThePreviewAndSendsOnlyAfterAChatIsChosen() {
        val picks = mutableListOf<String>()
        var sends = 0
        var state by mutableStateOf(ChatPickerState(share = SharePreview("Trip photos", itemCount = 3), chats = chats))
        compose.setContent {
            ChatPickerScreen(state = state, onQuery = {}, onPick = { picks += it }, onSend = { sends++ }, onBack = {})
        }
        compose.onNodeWithTag(ChatPickerTags.PREVIEW).assertExists()
        compose.onNodeWithText("3 مورد").assertExists()
        compose.onNodeWithText("Trip photos").assertExists()
        compose.onNodeWithTag(ChatPickerTags.SEND).assertIsNotEnabled()
        compose.onNodeWithTag(ChatPickerTags.row("c2")).performClick()
        assertEquals(listOf("c2"), picks)

        state = state.copy(selected = "c2")
        compose.onNodeWithTag(ChatPickerTags.SEND).assertIsEnabled().performClick()
        compose.onNodeWithTag(ChatPickerTags.row("c2")).assertIsSelected()
        assertEquals(1, sends)
    }

    @Test
    fun voiceNoteModeOpensAChatDirectlyWithoutASendButton() {
        val picks = mutableListOf<String>()
        compose.setContent {
            ChatPickerScreen(
                state = ChatPickerState(voiceNote = true, chats = chats),
                onQuery = {},
                onPick = { picks += it },
                onSend = {},
                onBack = {},
            )
        }
        compose.onNodeWithText("یادداشت صوتی برای…").assertExists()
        compose.onNodeWithTag(ChatPickerTags.SEND).assertDoesNotExist()
        compose.onNodeWithTag(ChatPickerTags.row("c1")).performClick()
        assertEquals(listOf("c1"), picks)
    }

    @Test
    fun aFailedDeliveryIsExplained() {
        compose.setContent {
            ChatPickerScreen(
                state = ChatPickerState(share = SharePreview("x", 1), chats = chats, selected = "c1", failed = true),
                onQuery = {},
                onPick = {},
                onSend = {},
                onBack = {},
            )
        }
        compose.onNodeWithTag(ChatPickerTags.ERROR).assertExists()
    }
}
