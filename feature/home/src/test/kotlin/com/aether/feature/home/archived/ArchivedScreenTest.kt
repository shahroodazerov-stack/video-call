package com.aether.feature.home.archived

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.testing.HomeSamples
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ArchivedScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun archivedRowsOpenTheirChat() {
        val rows = listOf(HomeSamples.linus, HomeSamples.margaret).map { it.copy(archived = true) }.toImmutableList()
        val opened = mutableListOf<String>()
        compose.setContent {
            AetherTheme {
                ArchivedScreen(
                    ArchivedState(rows, loaded = true),
                    onOpenChat = { opened += it },
                    onSwipe = { _, _ -> },
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("بایگانی‌شده‌ها").assertExists()
        compose.onNodeWithText(rows[0].title, useUnmergedTree = true).performClick()
        assertEquals(listOf(rows[0].id), opened)
    }

    @Test
    fun anEmptyArchiveSaysSo() {
        compose.setContent {
            AetherTheme {
                ArchivedScreen(ArchivedState(persistentListOf(), loaded = true), onOpenChat = {}, onSwipe = { _, _ -> }, onBack = {})
            }
        }
        compose.onNodeWithTag(ArchivedTestTags.EMPTY).assertExists()
    }
}
