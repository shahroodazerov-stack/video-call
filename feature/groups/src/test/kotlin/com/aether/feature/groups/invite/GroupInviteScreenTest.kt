package com.aether.feature.groups.invite

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.aether.core.sync.groups.JoinState
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingInviteActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupInviteScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingInviteActions()
    private val shared = mutableListOf<String>()

    private fun show(state: GroupInviteUiState) = rule.setContent {
        GroupsUnderTest {
            GroupInviteScreen(state, actions, onBack = {}, snackbar = SnackbarHostState(), onShare = { shared += it }, onCopy = {})
        }
    }

    @Test
    fun adminSharesResetsAndApproves() {
        show(GroupSamples.invite())
        rule.onNodeWithContentDescription("رمزینه برای پیوستن به Lisbon trip").assertExists()
        rule.onNodeWithText("هم‌رسانی پیوند").performClick()
        assertEquals(listOf(GroupSamples.INVITE_URI), shared)
        rule.onNodeWithTag(InviteTags.RESET).performClick()
        val emeka = GroupSamples.userId(4)
        rule.onNodeWithTag(InviteTags.LIST).performScrollToNode(hasTestTag(InviteTags.request(emeka)))
        rule.onNodeWithText("Emeka Nwosu").assertExists()
        rule.onNodeWithTag(InviteTags.LIST).performScrollToNode(hasTestTag(InviteTags.request(GroupSamples.userId(5))))
        rule.onNodeWithTag(InviteTags.request(GroupSamples.userId(5))).assertExists()
        assertEquals(listOf("reset"), actions.calls)
    }

    @Test
    fun withoutALinkAdminsCreateOne() {
        show(GroupSamples.invite(withLink = false, requests = 0))
        rule.onNodeWithText("کسی در انتظار نیست").assertExists()
        rule.onNodeWithTag(InviteTags.CREATE).performClick()
        assertEquals(listOf("reset"), actions.calls)
    }

    @Test
    fun joinScreenFollowsTheRequestState() {
        var state by mutableStateOf(JoinGroupUiState(groupId = GroupSamples.GROUP_ID))
        var requested = 0
        val opened = mutableListOf<String>()
        rule.setContent {
            GroupsUnderTest {
                JoinGroupScreen(
                    state,
                    onBack = {},
                    onRequest = { requested++ },
                    onOpenGroup = { opened += it },
                    snackbar = SnackbarHostState(),
                )
            }
        }
        rule.onNodeWithTag(InviteTags.JOIN).performClick()
        assertEquals(1, requested)
        state = state.copy(joinState = JoinState.REQUESTED)
        rule.onNodeWithText("درخواست فرستاده شد. پس از تأیید مدیر افزوده خواهید شد.").assertExists()
        rule.onNodeWithTag(InviteTags.JOIN).assertDoesNotExist()
        state = state.copy(joinState = JoinState.JOINED)
        rule.onNodeWithTag(InviteTags.JOIN).performClick()
        assertEquals(listOf(GroupSamples.GROUP_ID), opened)
    }

    @Test
    fun invalidLinksSayso() {
        rule.setContent {
            GroupsUnderTest { JoinGroupScreen(JoinGroupUiState(valid = false), {}, {}, {}, SnackbarHostState()) }
        }
        rule.onNodeWithText("این پیوند دعوت معتبر نیست.").assertExists()
        rule.onNodeWithTag(InviteTags.JOIN).assertDoesNotExist()
    }
}
