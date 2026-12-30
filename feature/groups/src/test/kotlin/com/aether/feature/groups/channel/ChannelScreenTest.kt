package com.aether.feature.groups.channel

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingChannelActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ChannelScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingChannelActions()

    private fun show(state: ChannelUiState, shared: MutableList<String> = mutableListOf()) = rule.setContent {
        GroupsUnderTest { ChannelScreen(state, actions, {}, SnackbarHostState(), onShare = { shared += it }) }
    }

    @Test
    fun subscribersReactOpenCommentsAndUnsubscribe() {
        val state = GroupSamples.channel()
        show(state)
        rule.onNodeWithText("3,210 بازدید · 12/17/26, 9:41 AM").assertExists()
        val post = state.posts.first().id
        rule.onNodeWithTag(ChannelTags.react(post)).performClick()
        rule.onNodeWithTag(ChannelTags.comments(post)).performClick()
        rule.onNodeWithTag(ChannelTags.UNSUBSCRIBE).performClick()
        rule.onNodeWithTag(ChannelTags.PUBLISH).assertDoesNotExist()
        assertEquals(listOf("react:$post:\uD83D\uDC4D", "comments:$post", "unsubscribe"), actions.calls)
    }

    @Test
    fun ownersPublishAndShare() {
        val shared = mutableListOf<String>()
        show(GroupSamples.channel(owner = true).copy(draft = "hello"), shared)
        rule.onNodeWithTag(ChannelTags.DRAFT).performTextInput("!")
        rule.onNodeWithTag(ChannelTags.PUBLISH).performClick()
        rule.onNodeWithTag(ChannelTags.SHARE).performClick()
        assertEquals(listOf("draft:!hello", "publish"), actions.calls)
        assertEquals(1, shared.size)
    }

    @Test
    fun linkVisitorsSubscribe() {
        show(ChannelUiState(loading = false, known = false, canSubscribe = true))
        rule.onNodeWithTag(ChannelTags.SUBSCRIBE).performClick()
        assertEquals(listOf("subscribe"), actions.calls)
    }
}
