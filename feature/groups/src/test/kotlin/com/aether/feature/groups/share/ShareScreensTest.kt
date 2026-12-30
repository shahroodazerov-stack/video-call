package com.aether.feature.groups.share

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.aether.core.sync.share.CalendarEvent
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingShareActions
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ShareScreensTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingShareActions()

    @Test
    fun aetherContactsShareInOneTapAndPhoneContactsOpenThePicker() {
        var picked = 0
        rule.setContent {
            GroupsUnderTest {
                ShareContactScreen(GroupSamples.shareContact(), actions, {}, SnackbarHostState(), onPickPhoneContact = { picked++ })
            }
        }
        val ana = GroupSamples.shareContact().contacts.first()
        rule.onNodeWithTag(ShareTags.contact(ana.userId)).performClick()
        rule.onNodeWithTag(ShareTags.PICK_PHONE).performClick()
        rule.onNodeWithTag(ShareTags.CONTACT_SEARCH).performTextInput("in")
        assertEquals(listOf("aether:${ana.userId}", "query:in"), actions.calls)
        assertEquals(1, picked)
    }

    @Test
    fun aPickedPhoneContactIsPreviewedBeforeSending() {
        rule.setContent { GroupsUnderTest { ShareContactScreen(GroupSamples.pickedContact(), actions, {}, SnackbarHostState(), {}) } }
        rule.onNodeWithText("rui@example.org").assertExists()
        rule.onNodeWithTag(ShareTags.SEND_CONTACT).performClick()
        assertEquals(listOf("sendPicked"), actions.calls)
    }

    @Test
    fun theEventFormHidesTheTimeForAllDayEvents() {
        rule.setContent {
            GroupsUnderTest {
                CreateEventScreen(
                    GroupSamples.createEvent().copy(length = EventLength.ALL_DAY),
                    actions,
                    {},
                    SnackbarHostState(),
                )
            }
        }
        rule.onNodeWithText("تمام روز").assertIsSelected()
        rule.onAllNodesWithContentDescription("دقیقه").assertCountEquals(0)
        rule.onNodeWithTag(ShareTags.length(EventLength.HOURS_2)).performClick()
        rule.onNodeWithTag(ShareTags.EVENT_SEND).performScrollTo().performClick()
        assertEquals(listOf("length:HOURS_2", "send"), actions.calls)
    }

    @Test
    fun rsvpChipsShowCountsAndAnswer() {
        var added = 0
        rule.setContent { GroupsUnderTest { EventScreen(GroupSamples.event(), actions, {}, onAddToCalendar = { added++ }) } }
        rule.onNodeWithText("حاضر · 2").assertExists()
        rule.onNodeWithTag(ShareTags.rsvp(RsvpResponse.DECLINED)).performClick()
        rule.onNodeWithTag(ShareTags.ADD_TO_CALENDAR).performClick()
        assertEquals(listOf("rsvp:DECLINED"), actions.calls)
        assertEquals(1, added)
    }

    @Test
    fun whenTextCoversTimedMultiDayAndAllDayEvents() {
        val default = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val zone = ZoneId.of("Europe/Lisbon")
            val timed = CalendarEvent("u", "T", Instant.parse("2026-12-20T18:00:00Z"), Instant.parse("2026-12-20T20:00:00Z"))
            assertEquals("Sunday, December 20, 2026 · 6:00 PM – 8:00 PM", EventViewModel.whenText(timed, zone).replace('\u202f', ' '))
            val allDay = timed.copy(
                start = Instant.parse("2026-12-24T00:00:00Z"),
                end = Instant.parse("2026-12-26T00:00:00Z"),
                allDay = true,
            )
            assertTrue(EventViewModel.whenText(allDay, zone).contains(" – "))
        } finally {
            Locale.setDefault(default)
        }
    }
}
