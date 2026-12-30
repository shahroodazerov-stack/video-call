package com.aether.feature.stories.hub

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.relation.StoryAuthorSummary
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.feature.stories.testing.StoriesUnderTest
import com.aether.feature.stories.testing.StorySamples
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class StoriesHubTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.parse("2026-12-18T10:00:00Z")

    @Test
    fun mapperPutsOwnStoryApartAndRingsUnseenAuthors() {
        val self = StorySamples.userId(3)
        val authors = listOf(
            StoryAuthorSummary(self, now.minus(Duration.ofMinutes(12)), storyCount = 1, unseenCount = 0),
            StoryAuthorSummary(StorySamples.userId(0), now.minus(Duration.ofMinutes(5)), storyCount = 3, unseenCount = 2),
            StoryAuthorSummary(StorySamples.userId(1), now.plusSeconds(30), storyCount = 1, unseenCount = 0),
        )
        val amara = UserEntity(StorySamples.userId(0), displayName = "Amara", createdAt = now, updatedAt = now)
        val people = mapOf(amara.id to amara)

        val state = StoriesHubMapper.map(authors, people, self, now)

        assertEquals(self, state.mine?.authorId)
        assertEquals(listOf(StorySamples.userId(0), StorySamples.userId(1)), state.others.map { it.authorId })
        assertEquals("Amara", state.others[0].name)
        assertEquals(StoryRingState.Unseen, state.others[0].avatar.story)
        assertEquals(StoryRingState.Seen, state.others[1].avatar.story)
        assertEquals(5L, state.others[0].latestMinutesAgo)
        assertEquals(0L, state.others[1].latestMinutesAgo)
        assertNull(StoriesHubMapper.map(authors.drop(1), people, self, now).mine)

        val muted = StoriesHubMapper.map(authors, people, self, now, muted = setOf(amara.id))
        assertEquals(listOf(StorySamples.userId(1)), muted.others.map { it.authorId })
        assertEquals(listOf(amara.id), muted.muted.map { it.authorId })
        assertEquals(StoryRingState.Seen, muted.muted.single().avatar.story)
    }

    @Test
    fun authorsOpenTheirStoriesAndAddOpensTheStudio() {
        val opened = mutableListOf<String>()
        var created = 0
        rule.setContent { StoriesUnderTest { StoriesHubScreen(StorySamples.hub(), { opened += it }, { created++ }, onBack = {}) } }
        rule.onNodeWithText("3 تازه · 5 دقیقه پیش").assertIsDisplayed()
        rule.onNodeWithTag(StoriesHubTestTags.author(StorySamples.userId(1))).performClick()
        rule.onNodeWithTag(StoriesHubTestTags.MY_STORY).performClick()
        rule.onNodeWithTag(StoriesHubTestTags.ADD).performClick()
        assertEquals(listOf(StorySamples.userId(1), StorySamples.userId(3)), opened)
        assertEquals(1, created)
    }

    @Test
    fun withoutStoriesTheHubInvitesYouToPostAndExplainsTheEmptyState() {
        var created = 0
        rule.setContent { StoriesUnderTest { StoriesHubScreen(StoriesHubUiState(loading = false), {}, { created++ }, onBack = null) } }
        rule.onNodeWithTag(StoriesHubTestTags.EMPTY).assertIsDisplayed()
        rule.onNodeWithTag(StoriesHubTestTags.MY_STORY).performClick()
        assertEquals(1, created)
    }
}
