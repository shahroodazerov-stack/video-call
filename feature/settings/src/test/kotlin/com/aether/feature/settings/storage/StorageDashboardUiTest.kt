package com.aether.feature.settings.storage

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.autodownload.AutoDownloadCategory
import com.aether.core.media.autodownload.AutoDownloadNetwork
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class StorageDashboardUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun cleanLargeFilesAsksForConfirmationThenRuns() {
        var cleaned = 0
        val chats = persistentListOf(ChatStorageUi("01ARZ3NDEKTSV4RRFFQ69G5FAV", "Design team", 12_000_000, 4))
        val state = StorageUiState(
            loading = false,
            totalMediaBytes = 12_000_000,
            totalFiles = 4,
            chats = chats,
            slices = StorageMath.slices(chats),
        )
        rule.setContent {
            AetherTheme {
                StorageDashboardScreen(
                    state = state,
                    onBack = {},
                    actions = StorageActions(
                        onCleanLargeFiles = { cleaned++ },
                        onClearMediaCache = {},
                        onClearChat = {},
                        onPeriod = {},
                        onDismissResult = {},
                    ),
                )
            }
        }
        rule.onNodeWithTag(StorageTestTags.RAFT).assertIsDisplayed()
        rule.onNodeWithTag(StorageTestTags.CLEAN_LARGE).performClick()
        assertEquals(0, cleaned)
        rule.onNodeWithTag(StorageTestTags.CONFIRM).performClick()
        assertEquals(1, cleaned)
    }

    @Test
    fun switchingOffWifiPhotosReportsThatCell() {
        var change: Triple<AutoDownloadNetwork, AutoDownloadCategory, Boolean>? = null
        rule.setContent {
            AetherTheme {
                StorageDashboardScreen(
                    state = StorageUiState(loading = false),
                    onBack = {},
                    actions = StorageActions({}, {}, {}, {}, {}, { network, category, on -> change = Triple(network, category, on) }),
                )
            }
        }
        val tag = StorageTestTags.autoDownload(AutoDownloadNetwork.WIFI, AutoDownloadCategory.PHOTOS)
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag))
        rule.onNodeWithTag(tag).performClick()
        assertEquals(Triple(AutoDownloadNetwork.WIFI, AutoDownloadCategory.PHOTOS, false), change)
    }
}
