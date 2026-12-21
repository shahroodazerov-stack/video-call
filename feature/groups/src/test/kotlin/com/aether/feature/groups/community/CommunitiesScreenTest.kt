package com.aether.feature.groups.community

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.feature.groups.testing.GroupsUnderTest
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class CommunitiesScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: CommunitiesUiState) = rule.setContent {
        GroupsUnderTest { CommunitiesScreen(state, onBack = {}, onOpen = { log += "open:$it" }, onCreate = { log += "create" }) }
    }

    @Test
    fun listsCommunitiesAndOpensOne() {
        show(
            CommunitiesUiState(
                loading = false,
                communities = persistentListOf(
                    CommunitySummaryUi("c1", "Climbers", description = null, topicCount = 3, isAdmin = true),
                    CommunitySummaryUi("c2", "Neighbours", description = "Block 7", topicCount = 1, isAdmin = false),
                ),
            ),
        )
        rule.onNodeWithText("3 topics").assertIsDisplayed()
        rule.onNodeWithText("Block 7").assertIsDisplayed()
        rule.onNodeWithTag(CommunitiesTags.row("c2")).performClick()
        rule.onNodeWithTag(CommunitiesTags.CREATE).performClick()
        assertEquals(listOf("open:c2", "create"), log)
    }

    @Test
    fun emptyStateExplainsCommunities() {
        show(CommunitiesUiState(loading = false))
        rule.onNodeWithTag(CommunitiesTags.EMPTY).assertIsDisplayed()
    }
}
