package com.aether.feature.groups.info

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import com.aether.core.database.model.GroupRole
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingInfoActions
import com.aether.feature.groups.testing.recordingNavigation
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupInfoScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingInfoActions()
    private val navigation = mutableListOf<String>()

    private fun show(state: GroupInfoUiState) {
        rule.setContent {
            GroupsUnderTest {
                val members = remember { flowOf(PagingData.from(GroupSamples.members)) }.collectAsLazyPagingItems()
                GroupInfoScreen(state, members, actions, recordingNavigation(navigation), remember { SnackbarHostState() }, onPickIcon = {})
            }
        }
    }

    @Test
    fun ownerSeesAdminControlsAndMemberTapsOpenTheSheet() {
        show(GroupInfoUiState(loading = false, header = GroupSamples.header(GroupRole.OWNER)))
        rule.onAllNodesWithText("Lisbon trip")[0].assertIsDisplayed()
        rule.onNodeWithTag(GroupInfoTags.ADD_MEMBERS).assertIsDisplayed()
        rule.onNodeWithTag(GroupInfoTags.member(GroupSamples.userId(2))).performClick()
        assertEquals(listOf("member:${GroupSamples.userId(2)}"), actions.calls)
    }

    @Test
    fun plainMembersCannotAddPeopleAndTheSelfRowIsInert() {
        show(GroupInfoUiState(loading = false, header = GroupSamples.header(GroupRole.MEMBER)))
        assertTrue(rule.onAllNodesWithTagCount(GroupInfoTags.ADD_MEMBERS) == 0)
        rule.onNodeWithTag(GroupInfoTags.member("self")).performClick()
        assertTrue(actions.calls.isEmpty())
    }

    @Test
    fun memberSheetOffersOnlyTheAllowedActions() {
        val target = GroupSamples.members[3]
        show(
            GroupInfoUiState(
                loading = false,
                header = GroupSamples.header(GroupRole.ADMIN),
                selectedMember = MemberActionsUi(target, persistentListOf(GroupRole.MODERATOR), canRemove = true),
            ),
        )
        rule.onNodeWithText("Make moderator", substring = true).performClick()
        assertEquals("role:${target.userId}:MODERATOR", actions.calls.last())
        rule.onNodeWithText("Remove from group", substring = true).performClick()
        assertEquals("remove:${target.userId}", actions.calls.last())
        rule.onNodeWithText("Report ${target.name}").performClick()
        assertEquals("report:${target.userId}", navigation.last())
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size
}
