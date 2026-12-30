package com.aether.feature.groups.location

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.aether.core.sync.location.LiveDuration
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingLocationActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ShareLocationScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingLocationActions()
    private var permissionAsked = 0

    private fun show(state: ShareLocationUiState) = rule.setContent {
        GroupsUnderTest { ShareLocationScreen(state, actions, {}, SnackbarHostState(), onRequestPermission = { permissionAsked++ }) }
    }

    @Test
    fun withoutPermissionOnlyTheGrantRowShows() {
        show(ShareLocationUiState())
        rule.onNodeWithTag(LocationTags.ALLOW).performClick()
        rule.onNodeWithTag(LocationTags.SEND_PIN).assertDoesNotExist()
        assertEquals(1, permissionAsked)
    }

    @Test
    fun pinsAndLiveSharesAreSentWithTheChosenWindow() {
        show(GroupSamples.location().copy(label = ""))
        rule.onNodeWithText("\u206638.71388, -9.13945\u2069 · با دقت 18 متر").assertExists()
        rule.onNodeWithTag(LocationTags.LABEL).performTextInput("Café")
        rule.onNodeWithTag(LocationTags.SEND_PIN).performClick()
        rule.onNodeWithTag(LocationTags.duration(LiveDuration.HOURS_8)).performScrollTo().performClick()
        rule.onNodeWithTag(LocationTags.START_LIVE).performScrollTo().performClick()
        assertEquals(listOf("label:Café", "pin", "duration:HOURS_8", "live"), actions.calls)
    }

    @Test
    fun aRunningShareCanBeStopped() {
        show(GroupSamples.location(live = true))
        rule.onNodeWithTag(LocationTags.START_LIVE).assertDoesNotExist()
        rule.onNodeWithTag(LocationTags.STOP_LIVE).performScrollTo().performClick()
        assertEquals(listOf("stop"), actions.calls)
    }
}
