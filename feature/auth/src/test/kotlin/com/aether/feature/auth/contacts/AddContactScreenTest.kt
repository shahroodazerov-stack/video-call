package com.aether.feature.auth.contacts

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.aether.core.designsystem.permission.OPEN_SETTINGS_TAG
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.testing.ContactSamples
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddContactScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: AddContactUiState) = rule.setContent {
        AetherTheme {
            AddContactScreen(state, ContactSamples.actions(log), scanner = { Box(it.testTag("fake-camera")) })
        }
    }

    @Test
    fun findAndScanAreOffered() {
        show(ContactSamples.empty)
        rule.onNodeWithTag(AddContactTestTags.FIND).performClick()
        rule.onNodeWithTag(AddContactTestTags.LIST).performScrollToNode(hasTestTag(AddContactTestTags.SCAN))
        rule.onNodeWithTag(AddContactTestTags.MY_CODE).assertIsDisplayed()
        rule.onNodeWithTag(AddContactTestTags.SCAN).performClick()
        assertEquals(listOf("find", "scan"), log)
    }

    @Test
    fun resultsAndContactsAreListed() {
        show(ContactSamples.found)
        rule.onNodeWithText("214 شماره بررسی شد، 2 نفر در پیام‌رسان هستند.").assertIsDisplayed()
        rule.onNodeWithTag(AddContactTestTags.ADD_STATUS).assertIsDisplayed()
        rule.onNodeWithTag(AddContactTestTags.ADD).assertIsEnabled().performClick()
        rule.onNodeWithTag(AddContactTestTags.LIST).performScrollToNode(hasTestTag(AddContactTestTags.contact(ContactSamples.grace.id)))
        rule.onNodeWithText("Grace Hopper").assertIsDisplayed()
        rule.onNodeWithText("Grace Hopper").performClick()
        assertEquals(listOf("add", "open:${ContactSamples.grace.id}"), log)
    }

    @Test
    fun aDeniedPermissionOffersTheSystemSettings() {
        show(ContactSamples.denied)
        rule.onNodeWithTag(OPEN_SETTINGS_TAG).assertIsDisplayed()
    }

    @Test
    fun anInvalidUsernameCannotBeAdded() {
        show(ContactSamples.found.copy(username = "x"))
        rule.onNodeWithTag(AddContactTestTags.ADD).assertIsNotEnabled()
    }

    @Test
    fun theScannerOverlayCanBeClosed() {
        show(ContactSamples.scanning)
        rule.onNodeWithTag("fake-camera").assertExists()
        rule.onNodeWithTag(AddContactTestTags.SCANNER_CLOSE).performClick()
        assertEquals(listOf("close"), log)
    }
}
