package com.aether.feature.groups.device

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.model.ChatType
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.ChatSnapshot
import com.aether.feature.groups.testing.GroupsUnderTest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupDeviceRowsTest {
    @get:Rule
    val rule = createComposeRule()

    private val chat = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZC")
    private val eraser = mockk<ChatHistoryEraser>(relaxed = true) { coEvery { deleteChat(any()) } returns true }
    private val secure = MutableStateFlow(false)
    private val chats = mockk<ChatRepository>(relaxed = true) {
        every { observeChat(chat) } returns secure.map { on ->
            val at = Instant.EPOCH
            ChatSnapshot(ChatEntity(id = chat, type = ChatType.GROUP, isScreenSecure = on, createdAt = at, updatedAt = at), null, null, 2)
        }
    }
    private var deleted = 0

    private fun show(isMember: Boolean) {
        val viewModel = GroupDeviceViewModel(eraser, chats)
        rule.setContent {
            GroupsUnderTest { GroupDeviceRows(chat.toString(), isMember, onDeleted = { deleted++ }, viewModel = viewModel) }
        }
    }

    @Test
    fun membersCanOnlyClearTheirHistory() {
        show(isMember = true)
        rule.onAllNodesWithTag("group-info-delete").assertCountEquals(0)
        rule.onNodeWithTag("group-info-clear").performClick()
        rule.onNodeWithTag("group-erase-confirm").performClick()
        rule.waitForIdle()
        coVerify { eraser.clearHistory(chat) }
        assertEquals(0, deleted)
    }

    @Test
    fun screenSecurityTogglesForThisChat() {
        show(isMember = true)
        rule.onNodeWithTag("group-info-screen-secure").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        coVerify { chats.setScreenSecure(chat, true) }
        secure.value = true
        rule.waitForIdle()
        rule.onNodeWithTag("group-info-screen-secure").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        coVerify { chats.setScreenSecure(chat, false) }
    }

    @Test
    fun aLeftGroupCanBeDeletedAndTheScreenCloses() {
        show(isMember = false)
        rule.onNodeWithTag("group-info-delete").performClick()
        rule.onNodeWithTag("group-erase-confirm").performClick()
        rule.waitUntil { deleted == 1 }
        coVerify { eraser.deleteChat(chat) }
    }
}
