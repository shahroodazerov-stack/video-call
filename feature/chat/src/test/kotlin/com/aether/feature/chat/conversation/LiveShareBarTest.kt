package com.aether.feature.chat.conversation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.conversation.components.LiveShareBar
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A running live share is visible in its chat and can be stopped from there. */
@RunWith(RobolectricTestRunner::class)
class LiveShareBarTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theBarStopsTheShare() {
        var stops = 0
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                LiveShareBar(Instant.parse("2026-12-21T14:30:00Z"), onStop = { stops++ })
            }
        }
        rule.onNodeWithTag("live-share-bar").assertIsDisplayed()
        rule.onNodeWithTag("live-share-stop").performClick()
        assertEquals(1, stops)
    }
}
