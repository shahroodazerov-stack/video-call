package com.aether.feature.home.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.testing.HomeSamples
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Phase 087 — swipe detents with haptic ticks, accessible row actions and the Quick-Peek card. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class SwipeAndPeekTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()
    private val ticks = mutableListOf<HapticEvent>()
    private val haptics = object : AetherHaptics {
        override fun perform(event: HapticEvent) {
            ticks += event
        }

        override fun cancel() = Unit
    }

    private fun showRow(row: ChatRowUi, direction: LayoutDirection = LayoutDirection.Ltr) = rule.setContent {
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            AetherTheme {
                Column {
                    SwipeableChatRow(
                        row,
                        onClick = { log += "open" },
                        onLongClick = { log += "peek" },
                        onAction = { log += it.name },
                        haptics = haptics,
                    )
                }
            }
        }
    }

    private fun swipe(endX: (Float) -> Float, startX: (Float) -> Float) {
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeRight(startX = startX(width.toFloat()), endX = endX(width.toFloat()), durationMillis = 600)
        }
        rule.waitForIdle()
    }

    @Test
    fun aShortSwipeTowardsTheEndTogglesReadWithOneTick() {
        showRow(HomeSamples.ada)
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeRight(startX = 10f, endX = 10f + 88f * density * 1.3f, durationMillis = 600)
        }
        rule.waitForIdle()
        assertEquals(listOf("ToggleRead"), log)
        assertEquals(listOf(HapticEvent.SwipeReplyThreshold), ticks)
    }

    @Test
    fun aLongSwipeTowardsTheEndPinsAndTicksAtEachDetent() {
        showRow(HomeSamples.ada)
        swipe(endX = { it - 1f }, startX = { 1f })
        assertEquals(listOf("TogglePin"), log)
        assertEquals(2, ticks.size)
    }

    @Test
    fun swipesTowardsTheStartMuteThenArchive() {
        showRow(HomeSamples.ada)
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeLeft(startX = width - 10f, endX = width - 10f - 88f * density * 1.3f, durationMillis = 600)
        }
        rule.waitForIdle()
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeLeft(startX = width - 1f, endX = 1f, durationMillis = 600)
        }
        rule.waitForIdle()
        assertEquals(listOf("ToggleMute", "ToggleArchive"), log)
    }

    @Test
    fun inRtlTheEndEdgeIsOnTheLeft() {
        showRow(HomeSamples.ada, LayoutDirection.Rtl)
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeLeft(startX = width - 10f, endX = width - 10f - 88f * density * 1.3f, durationMillis = 600)
        }
        rule.waitForIdle()
        assertEquals(listOf("ToggleRead"), log)
    }

    @Test
    fun aSmallDragDoesNothingAndATapStillOpens() {
        showRow(HomeSamples.ada)
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performTouchInput {
            swipeRight(startX = 10f, endX = 10f + 40f * density, durationMillis = 400)
        }
        rule.waitForIdle()
        rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id)).performClick()
        assertEquals(listOf("open"), log)
        assertEquals(emptyList<HapticEvent>(), ticks)
    }

    @Test
    fun everyActionIsAvailableToAccessibilityServicesWithStateAwareLabels() {
        showRow(HomeSamples.ada)
        val row = rule.onNodeWithTag(HomeTestTags.row(HomeSamples.ada.id))
        val labels = row.fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertEquals(listOf("نشانه‌گذاری به‌عنوان خوانده‌شده", "برداشتن سنجاق", "بی‌صدا کردن", "بایگانی کردن"), labels)
        row.fetchSemanticsNode().config[SemanticsActions.CustomActions][3].action()
        row.performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals("نگاه سریع", row.fetchSemanticsNode().config[SemanticsActions.OnLongClick].label)
        assertEquals(listOf("ToggleArchive", "peek"), log)
    }

    @Test
    fun quickPeekShowsTheLastMessagesAndOpensOrCloses() {
        rule.setContent {
            AetherTheme { HomeScreen(HomeSamples.peeking, HomeSamples.actions(log), events = HomeSamples.events(log)) }
        }
        rule.onNodeWithTag(HomeTestTags.peekMessage("p1")).assertExists()
        rule.onNodeWithTag(HomeTestTags.peekMessage("p3")).assertExists()
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Ada Lovelace")).assertExists()
        rule.onNodeWithContentDescription("بستن پیش‌نمایش").assertExists()
        rule.onNodeWithTag(HomeTestTags.PEEK_CLOSE).performClick()
        rule.onNodeWithTag(HomeTestTags.PEEK_OPEN).performClick()
        assertEquals(listOf("close-peek", "close-peek", "chat:c-ada"), log)
    }

    @Test
    fun longPressingARowInTheListAsksForAPeek() {
        rule.setContent {
            AetherTheme { HomeScreen(HomeSamples.populated, HomeSamples.actions(log), events = HomeSamples.events(log)) }
        }
        rule.onNodeWithTag(HomeTestTags.row("c-grace")).performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag(HomeTestTags.row("c-grace"))
            .fetchSemanticsNode().config[SemanticsActions.CustomActions][2].action()
        assertEquals(listOf("peek:c-grace", "swipe:c-grace:${ChatSwipeAction.ToggleMute}"), log)
    }
}
