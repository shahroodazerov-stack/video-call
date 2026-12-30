package com.aether.feature.groups.permissions

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.SlowMode
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingPermissionsActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupPermissionsScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingPermissionsActions()

    private fun show(state: GroupPermissionsUiState) = rule.setContent {
        GroupsUnderTest { GroupPermissionsScreen(state, actions, onBack = {}, snackbar = SnackbarHostState()) }
    }

    @Test
    fun adminTogglesPermissionsSlowModeAndApproval() {
        show(GroupSamples.permissions())
        rule.onNodeWithTag(PermissionsTags.toggle(GroupAction.SEND_MESSAGES)).assertIsOn().performClick()
        rule.onNodeWithTag(PermissionsTags.toggle(GroupAction.SEND_MEDIA)).assertIsOff().performClick()
        rule.onNodeWithTag(PermissionsTags.slowMode(SlowMode.FIVE_MINUTES)).performClick()
        rule.onNodeWithTag(PermissionsTags.LIST).performScrollToNode(hasTestTag(PermissionsTags.APPROVAL))
        rule.onNodeWithTag(PermissionsTags.APPROVAL).performClick()
        assertEquals(
            listOf("toggle:SEND_MESSAGES:false", "toggle:SEND_MEDIA:true", "slow:FIVE_MINUTES", "approval:false"),
            actions.calls,
        )
    }

    @Test
    fun adminSeesTheDecryptedLog() {
        show(GroupSamples.permissions())
        rule.onNodeWithTag(PermissionsTags.LIST).performScrollToNode(hasTestTag(PermissionsTags.LOG_ROW))
        rule.onNodeWithText("Amara Okafor، عضو پیشین را حذف کرد").assertExists()
    }

    @Test
    fun membersSeeReadOnlySettingsAndNoLog() {
        show(GroupSamples.permissions(canEdit = false))
        rule.onNodeWithText("تنها مدیران می‌توانند این تنظیمات را تغییر دهند.").assertExists()
        rule.onNodeWithTag(PermissionsTags.toggle(GroupAction.SEND_MESSAGES)).assertIsNotEnabled().performClick()
        rule.onAllNodesWithTag(PermissionsTags.LOG_ROW).assertCountEquals(0)
        assertEquals(emptyList<String>(), actions.calls)
    }
}
