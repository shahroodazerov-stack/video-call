package com.aether.feature.stories.viewer

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import com.aether.feature.stories.testing.StoriesUnderTest
import com.aether.feature.stories.testing.StoriesVariant
import com.aether.feature.stories.testing.StorySamples
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class StoryViewerScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val calls = mutableListOf<String>()

    private val actions = StoryViewerActions(
        onNext = { calls += "next" },
        onPrevious = { calls += "previous" },
        onHold = { calls += "hold:$it" },
        onClose = { calls += "close" },
        onStartReply = { calls += "reply" },
        onCancelReply = { calls += "cancel" },
        onSendReply = { calls += "send:$it" },
        onReact = { calls += "react:$it" },
        onShowViewers = { calls += "viewers:$it" },
        onDelete = { calls += "delete" },
        onReport = { calls += "report" },
    )

    private fun show(state: StoryViewerUiState, variant: StoriesVariant = StoriesVariant.Dark) {
        rule.setContent { StoriesUnderTest(variant) { StoryViewerScreen(state, actions) } }
    }

    @Test
    fun oneProgressBarPerStoryAndTheCurrentSlideIsDescribed() {
        show(StorySamples.viewer(index = 1))
        rule.onAllNodesWithTag(StoryViewerTestTags.progress(0)).assertCountEquals(1)
        rule.onNodeWithTag(StoryViewerTestTags.progress(2)).assertIsDisplayed()
        rule.onNodeWithText("Tram 28 is a rollercoaster").assertIsDisplayed()
        rule.onNodeWithText(StorySamples.names[0]).assertIsDisplayed()
    }

    @Test
    fun tappingTheTrailingSideAdvancesAndTheLeadingSideGoesBack() {
        show(StorySamples.viewer())
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { click(centerRight) }
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { click(centerLeft) }
        assertEquals(listOf("next", "previous"), calls.filterNot { it.startsWith("hold") })
        assertTrue("a press pauses then resumes", calls.containsAll(listOf("hold:true", "hold:false")))
    }

    @Test
    fun tapZonesAreMirroredRightToLeft() {
        show(StorySamples.viewer(), StoriesVariant.Rtl)
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { click(centerRight) }
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { click(centerLeft) }
        assertEquals(listOf("previous", "next"), calls.filterNot { it.startsWith("hold") })
    }

    @Test
    fun swipeDownClosesAndSwipeUpStartsAPrivateReply() {
        show(StorySamples.viewer())
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { swipeDown() }
        rule.onNodeWithTag(StoryViewerTestTags.SURFACE).performTouchInput { swipeUp() }
        assertEquals(listOf("close", "reply"), calls.filter { it == "close" || it == "reply" })
    }

    @Test
    fun repliesAndReactionsAreSentForOtherPeoplesStories() {
        show(StorySamples.viewer().copy(replying = true))
        rule.onNodeWithTag(StoryViewerTestTags.REPLY_FIELD).performTextInput("Save me a nata")
        rule.onNodeWithTag(StoryViewerTestTags.REPLY_SEND).performClick()
        assertEquals(listOf("send:Save me a nata"), calls)
        rule.onNodeWithTag(StoryViewerTestTags.DELETE).assertDoesNotExist()
    }

    @Test
    fun someoneElsesStoryCanBeReported() {
        show(StorySamples.viewer())
        rule.onNodeWithTag(StoryViewerTestTags.REPORT).performClick()
        assertEquals(listOf("report"), calls)
    }

    @Test
    fun quickReactionsAndTheReplyPillAreOffered() {
        show(StorySamples.viewer())
        rule.onNodeWithTag(StoryViewerTestTags.reaction(QuickReactions[1])).performClick()
        rule.onNodeWithTag(StoryViewerTestTags.REPLY_OPEN).performClick()
        rule.onNodeWithTag(StoryViewerTestTags.CLOSE).performClick()
        assertEquals(listOf("react:${QuickReactions[1]}", "reply", "close"), calls)
        rule.onNodeWithTag(StoryViewerTestTags.VIEWERS).assertDoesNotExist()
    }

    @Test
    fun ownStoriesShowViewersAndCanBeDeleted() {
        show(StorySamples.viewer(own = true))
        rule.onNodeWithText("دیده‌شده توسط 3 نفر").assertIsDisplayed()
        rule.onNodeWithTag(StoryViewerTestTags.VIEWERS).performClick()
        rule.onNodeWithTag(StoryViewerTestTags.DELETE).performClick()
        assertEquals(listOf("viewers:true", "delete"), calls)
        rule.onNodeWithTag(StoryViewerTestTags.REPLY_OPEN).assertDoesNotExist()
    }

    @Test
    fun ownStoryThatHasNotLeftThePhoneSaysSoInsteadOfAViewCount() {
        val own = StorySamples.viewer(own = true)
        show(own.copy(slides = own.slides.map { it.copy(post = PostState.Failed) }.toImmutableList()))
        rule.onNodeWithText("هنوز ارسال نشده است. دوباره تلاش می‌شود.").assertIsDisplayed()
        rule.onNodeWithText("دیده‌شده توسط 3 نفر").assertDoesNotExist()
    }

    @Test
    fun theViewersSheetListsWhoSawTheStoryWithTheirReaction() {
        show(StorySamples.ownWithViewers())
        rule.onNodeWithTag(StoryViewerTestTags.VIEWERS_SHEET).assertIsDisplayed()
        rule.onNodeWithText(StorySamples.names[1]).assertIsDisplayed()
        rule.onNodeWithText("🔥").assertIsDisplayed()
    }

    @Test
    fun mediaWithoutTheFullFileShowsThePendingBadge() {
        show(StorySamples.viewer(index = 2))
        rule.onNodeWithTag(StoryViewerTestTags.PREVIEW_BADGE).assertIsDisplayed()
    }

    @Test
    fun aPlayingSlideAdvancesWhenItsTimerRunsOut() {
        rule.mainClock.autoAdvance = false
        show(StorySamples.viewer(paused = false))
        rule.mainClock.advanceTimeBy(StoryPlayback.TEXT_MILLIS + 500)
        rule.waitForIdle()
        assertEquals(listOf("next"), calls)
    }

    @Test
    fun aPausedSlideNeverAdvances() {
        rule.mainClock.autoAdvance = false
        show(StorySamples.viewer(paused = true))
        rule.mainClock.advanceTimeBy(StoryPlayback.TEXT_MILLIS * 2)
        rule.waitForIdle()
        assertTrue(calls.isEmpty())
    }
}
