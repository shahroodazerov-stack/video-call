package com.aether.feature.groups.mute

import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.sync.chat.MuteDuration
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingMuteActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ChatMuteScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingMuteActions()

    @Test
    fun everyWindowAndTheOverrideAreOffered() {
        var alerts = 0
        rule.setContent { GroupsUnderTest { ChatMuteScreen(ChatMuteUiState(), actions, {}, onCustomAlerts = { alerts++ }) } }
        rule.onNodeWithTag(MuteTags.OFF).assertIsSelected()
        MuteDuration.entries.forEach { rule.onNodeWithTag(MuteTags.duration(it)).performClick() }
        rule.onNodeWithTag(MuteTags.MENTIONS).performClick()
        rule.onNodeWithTag(MuteTags.CUSTOM_ALERTS).performClick()
        assertEquals(listOf("mute:HOUR_1", "mute:HOURS_8", "mute:WEEK_1", "mute:ALWAYS", "mentions:true"), actions.calls)
        assertEquals(1, alerts)
    }

    @Test
    fun aTimedMuteShowsItsEndAndCanBeLifted() {
        rule.setContent {
            GroupsUnderTest {
                ChatMuteScreen(ChatMuteUiState(MuteDuration.WEEK_1, "12/24/26, 9:00 AM", notifyOnMentions = true), actions, {}, {})
            }
        }
        rule.onNodeWithTag(MuteTags.duration(MuteDuration.WEEK_1)).assertIsSelected()
        rule.onNodeWithText("تا 12/24/26, 9:00 AM").assertExists()
        rule.onNodeWithTag(MuteTags.MENTIONS).assertIsOn()
        rule.onNodeWithTag(MuteTags.OFF).performClick()
        assertEquals(listOf("unmute"), actions.calls)
    }
}
