package com.aether.feature.groups.erase

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.aether.core.common.id.Ulid
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.feature.groups.testing.GroupsUnderTest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupEraseRowsTest {
    @get:Rule
    val rule = createComposeRule()

    private val chat = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZC")
    private val eraser = mockk<ChatHistoryEraser>(relaxed = true) { coEvery { deleteChat(any()) } returns true }
    private var deleted = 0

    private fun show(isMember: Boolean) = rule.setContent {
        GroupsUnderTest {
            GroupEraseRows(chat.toString(), isMember, onDeleted = { deleted++ }, viewModel = GroupEraseViewModel(eraser))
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
    fun aLeftGroupCanBeDeletedAndTheScreenCloses() {
        show(isMember = false)
        rule.onNodeWithTag("group-info-delete").performClick()
        rule.onNodeWithTag("group-erase-confirm").performClick()
        rule.waitUntil { deleted == 1 }
        coVerify { eraser.deleteChat(chat) }
    }
}
