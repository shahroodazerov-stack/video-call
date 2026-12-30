package com.aether.feature.groups.community

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingCommunityActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class CommunityScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingCommunityActions()

    @Test
    fun opensTheFeedAndTopicsAndAdminsAddTopics() {
        val opened = mutableListOf<String>()
        val state = GroupSamples.community()
        rule.setContent { GroupsUnderTest { CommunityScreen(state, actions, {}, { opened += it }, SnackbarHostState()) } }
        rule.onNodeWithText("تنها مدیران می‌توانند در اینجا بنویسند").performClick()
        rule.onNodeWithText("Events").performClick()
        assertEquals(listOf(state.announcement!!.groupId, state.topics[1].groupId), opened)
        rule.onNodeWithTag(CommunityTags.LIST).performScrollToNode(hasTestTag(CommunityTags.ADD_TOPIC))
        rule.onNodeWithTag(CommunityTags.ADD_TOPIC).performClick()
        rule.onNodeWithTag(CommunityTags.TOPIC_FIELD).performTextInput("Gardening")
        rule.onNodeWithTag(CommunityTags.TOPIC_CREATE).performClick()
        assertEquals(listOf("topic:Gardening"), actions.calls)
    }

    @Test
    fun membersCannotAddTopics() {
        rule.setContent { GroupsUnderTest { CommunityScreen(GroupSamples.community(admin = false), actions, {}, {}, SnackbarHostState()) } }
        rule.onNodeWithTag(CommunityTags.ADD_TOPIC).assertDoesNotExist()
    }

    @Test
    fun createFlowForwardsEdits() {
        rule.setContent { GroupsUnderTest { CreateCommunityScreen(GroupSamples.createCommunity(), actions, {}, SnackbarHostState()) } }
        rule.onNodeWithTag(CommunityTags.topicChip("Media")).performClick()
        rule.onNodeWithTag(CommunityTags.CREATE_LIST).performScrollToNode(hasTestTag(CommunityTags.member(GroupSamples.userId(2))))
        rule.onNodeWithTag(CommunityTags.member(GroupSamples.userId(2))).performClick()
        rule.onNodeWithTag(CommunityTags.CREATE_LIST).performScrollToNode(hasTestTag(CommunityTags.CREATE))
        rule.onNodeWithTag(CommunityTags.CREATE).performClick()
        assertEquals(listOf("chip:Media", "member:${GroupSamples.userId(2)}", "create"), actions.calls)
    }
}
