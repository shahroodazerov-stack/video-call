package com.aether.feature.chat.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.conversation.components.MessageContent
import com.aether.feature.chat.conversation.components.MessageContentActions
import com.aether.feature.chat.media.ChatMediaHost
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.model.LocationUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.testing.message
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Location bubbles show the on-device map preview, and ask for one when a received pin has none yet. */
@RunWith(RobolectricTestRunner::class)
class LocationCardTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val host = mockk<ChatMediaHost>(relaxed = true)
    private val actions = MessageContentActions(
        onVote = { _, _ -> },
        onClosePoll = {},
        onShowVoters = {},
        onChecklistToggle = { _, _, _ -> },
        onChecklistAdd = { _, _ -> },
        onChecklistRemove = { _, _ -> },
        onOpenMedia = { _, _ -> },
        onOpenViewOnce = {},
        onOpenLocation = {},
        onOpenContact = {},
        onOpenLink = {},
        onPlayVoice = {},
    )

    private fun pin(n: Int, preview: String?, live: Boolean = false): MessageUiModel =
        message(n, outgoing = false, body = null, kind = MessageKind.LOCATION)
            .copy(location = LocationUi(52.52, 13.405, "Café", null, isLive = live, previewPath = preview))

    private fun show(message: MessageUiModel) = rule.setContent {
        AetherTheme(palette = AetherPalette.ObsidianVelvet) {
            CompositionLocalProvider(LocalChatMediaHost provides host) { MessageContent(message, actions, showSender = false) }
        }
    }

    @Test
    fun aPinWithoutPreviewAsksForOne() {
        val pin = pin(1, preview = null)
        show(pin)
        rule.onNodeWithText("Café").assertExists()
        rule.onNodeWithTag("location-preview-${pin.id}", useUnmergedTree = true).assertDoesNotExist()
        rule.waitForIdle()
        verify(exactly = 1) { host.renderLocationPreview(pin.id) }
    }

    @Test
    fun aRenderedPreviewIsShownAndNotRequestedAgain() {
        val file = File(tmp.root, "map.webp").apply { writeBytes(byteArrayOf(0)) }
        val pin = pin(2, preview = file.absolutePath)
        show(pin)
        rule.onNodeWithTag("location-preview-${pin.id}", useUnmergedTree = true).assertExists()
        verify(exactly = 0) { host.renderLocationPreview(any()) }
    }

    @Test
    fun liveLocationsDoNotRenderAStillPreview() {
        val pin = pin(3, preview = null, live = true)
        show(pin)
        rule.waitForIdle()
        verify(exactly = 0) { host.renderLocationPreview(any()) }
    }
}
