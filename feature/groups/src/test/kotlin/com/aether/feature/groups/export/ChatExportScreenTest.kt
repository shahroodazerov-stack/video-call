package com.aether.feature.groups.export

import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.sync.export.ExportFormat
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.RecordingExportActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ChatExportScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = RecordingExportActions()

    @Test
    fun zipOffersMediaAndEveryFormatCanBePicked() {
        rule.setContent { GroupsUnderTest { ChatExportScreen(ChatExportUiState(), actions, onBack = {}) } }
        rule.onNodeWithTag(ExportTags.format(ExportFormat.ZIP)).assertIsSelected()
        rule.onNodeWithTag(ExportTags.MEDIA).assertIsOn().performClick()
        rule.onNodeWithTag(ExportTags.format(ExportFormat.MARKDOWN)).performClick()
        rule.onNodeWithTag(ExportTags.format(ExportFormat.HTML)).performClick()
        rule.onNodeWithTag(ExportTags.EXPORT).performClick()
        assertEquals(listOf("media:false", "format:MARKDOWN", "format:HTML", "export"), actions.calls)
    }

    @Test
    fun textFormatsHideTheMediaSwitch() {
        rule.setContent { GroupsUnderTest { ChatExportScreen(ChatExportUiState(format = ExportFormat.HTML), actions, onBack = {}) } }
        rule.onNodeWithTag(ExportTags.MEDIA).assertDoesNotExist()
    }

    @Test
    fun outcomeReportsCountsAndFailures() {
        rule.setContent {
            GroupsUnderTest {
                ChatExportScreen(ChatExportUiState(outcome = ExportOutcome.Done(1, 0, 3)), actions, onBack = {})
            }
        }
        rule.onNodeWithText("1 پیام برون‌ریزی شد\n3 پرونده روی این گوشی نبود و کنار گذاشته شد").assertExists()
    }

    @Test
    fun failureIsShown() {
        rule.setContent { GroupsUnderTest { ChatExportScreen(ChatExportUiState(outcome = ExportOutcome.Failed), actions, onBack = {}) } }
        rule.onNodeWithText("نوشتن پرونده برون‌ریزی ممکن نشد. مسیر دیگری برگزینید.").assertExists()
    }
}
