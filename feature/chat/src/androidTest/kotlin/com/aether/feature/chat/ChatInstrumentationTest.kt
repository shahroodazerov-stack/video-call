package com.aether.feature.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.feature.chat.conversation.ComposerUi
import com.aether.feature.chat.conversation.ConversationUiState
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.TimelineItem
import com.aether.feature.chat.testing.BASE_MILLIS
import com.aether.feature.chat.testing.ConversationUnderTest
import com.aether.feature.chat.testing.RecordingCommands
import com.aether.feature.chat.testing.baseState
import com.aether.feature.chat.testing.item
import com.aether.feature.chat.testing.message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 099 — on-device Compose UI tests of the conversation: bubble clustering, swipe-to-reply, the reaction bloom,
 * offline queued send and right-to-left layout. Run with `./gradlew :feature:chat:connectedDebugAndroidTest`.
 */
@RunWith(AndroidJUnit4::class)
class ChatInstrumentationTest {
    @get:Rule
    val rule = createComposeRule()

    private val commands = RecordingCommands()

    // Newest first (reverse timeline). 1–3: Alice within 90 s (one cluster); 4: Alice again 10 minutes later.
    private val first = message(1, atMillis = BASE_MILLIS, body = "First of a burst")
    private val second = message(2, atMillis = BASE_MILLIS + 20_000, body = "second")
    private val third = message(3, atMillis = BASE_MILLIS + 40_000, body = "third")
    private val later = message(4, atMillis = BASE_MILLIS + 600_000, body = "Ten minutes later")
    private val own = message(5, atMillis = BASE_MILLIS + 620_000, outgoing = true, body = "On my way")
    private val rows: List<TimelineItem> = listOf(own, later, third, second, first).map(::item)

    private fun show(state: ConversationUiState = baseState, rtl: Boolean = false) {
        rule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                ConversationUnderTest(state, rows, commands)
            }
        }
        rule.waitForIdle()
    }

    /** Visible text bounds: the bubble carries the cluster/group spacing inside its row. */
    private fun bounds(message: MessageUiModel) = rule.onNodeWithText(message.body.orEmpty()).getUnclippedBoundsInRoot()

    @Test
    fun messagesWithin90SecondsClusterTightlyWhileLaterOnesStartANewGroup() {
        show()
        val clusterGap = bounds(second).top - bounds(first).bottom
        val groupGap = bounds(later).top - bounds(third).bottom
        assertTrue("cluster gap $clusterGap should be tighter than group gap $groupGap", clusterGap < groupGap)
    }

    @Test
    fun swipingABubbleRightStartsAReply() {
        show()
        rule.onNodeWithTag("message-${later.id}").performTouchInput {
            val start = left + 40.dp.toPx()
            swipeRight(startX = start, endX = start + 260.dp.toPx(), durationMillis = 400)
        }
        rule.waitForIdle()
        assertEquals(later.id, (commands.args("startReply").single() as MessageUiModel).id)
    }

    @Test
    fun longPressBloomsTheReactionBarAndTappingAnEmojiReacts() {
        show()
        rule.onNodeWithTag("message-${later.id}").performTouchInput { longClick(center) }
        rule.waitForIdle()
        val emoji = baseState.quickBar.first()
        rule.onAllNodesWithText(emoji, useUnmergedTree = true)[0].assertIsDisplayed().performClick()
        rule.waitForIdle()
        val args = commands.args("toggleReaction")
        assertEquals(later.id, (args[0] as MessageUiModel).id)
        assertEquals(emoji, args[1])
    }

    @Test
    fun offlineComposerStillSendsAndQueuedMessagesShowTheClock() {
        val queued = message(
            6,
            atMillis = BASE_MILLIS + 640_000,
            outgoing = true,
            body = "Queued while offline",
            tick = MessageTickStatus.Queued,
        )
        rule.setContent {
            // The composer text is state owned by the ViewModel; a draft typed offline arrives here as that state.
            val offline = baseState.copy(isOffline = true, composer = ComposerUi(text = "Still typing on a train"))
            ConversationUnderTest(offline, listOf(item(queued)) + rows, commands)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("offline-pill").assertIsDisplayed()
        rule.onNodeWithText("Queued while offline").assertIsDisplayed()
        rule.onNodeWithText("Still typing on a train").assertIsDisplayed()
        rule.onNodeWithTag("composer-trailing").performClick()
        rule.waitForIdle()
        assertTrue("send" in commands.names())
    }

    @Test
    fun rightToLeftMirrorsIncomingAndOutgoingBubbles() {
        show(rtl = true)
        val width = rule.onRoot().getUnclippedBoundsInRoot().right
        val incoming = rule.onNodeWithText("Ten minutes later").getUnclippedBoundsInRoot()
        val outgoing = rule.onNodeWithText("On my way").getUnclippedBoundsInRoot()
        assertTrue("incoming text should sit on the right in RTL", incoming.left > width / 2)
        assertTrue("outgoing text should sit on the left in RTL", outgoing.right < width / 2)
        rule.onNodeWithContentDescription("بازگشت").assertIsDisplayed()
    }
}
