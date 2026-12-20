package com.aether.app.screenshots

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aether.core.common.id.Ulid
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherWallpaper
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.feature.chat.conversation.ConversationActions
import com.aether.feature.chat.conversation.ConversationCommands
import com.aether.feature.chat.conversation.ConversationHeaderUi
import com.aether.feature.chat.conversation.ConversationScreen
import com.aether.feature.chat.conversation.ConversationUiState
import com.aether.feature.chat.emoji.QuickReactions
import com.aether.feature.chat.markdown.MarkdownParser
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.ReactionPillUi
import com.aether.feature.chat.model.TimelineItem
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Store screenshot of the shipped `ConversationScreen` (frosted header, wallpaper, bubbles with reactions and read
 * ticks, composer) over a fixed sample conversation. The sample people and messages exist only in this test source.
 */
@RunWith(AndroidJUnit4::class)
class StoreConversationScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun conversation() {
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                // A static wallpaper lets Compose reach idle before the capture.
                CompositionLocalProvider(LocalAetherWallpaper provides WallpaperSettings(lowPower = true)) {
                    val items = remember { flowOf(PagingData.from(Samples.timeline)) }.collectAsLazyPagingItems()
                    ConversationScreen(
                        state = Samples.state,
                        items = items,
                        emojiCatalog = null,
                        actions = ConversationActions(Samples.commands, onBack = {}, onNavigate = {}, now = { Samples.NOW }),
                    )
                }
            }
        }
        rule.waitForIdle()
        assertTrue(StoreScreenshots.capture(NAME).length() > 0)
    }

    private object Samples {
        val CHAT = id(0x7f)
        val NOW: Instant = Instant.parse("2026-05-14T18:45:00Z")
        private val start = NOW.minusSeconds(40 * 60).toEpochMilli()

        /** The screen only reads; every command is a no-op and every sheet source is empty. */
        val commands: ConversationCommands = Proxy.newProxyInstance(
            ConversationCommands::class.java.classLoader,
            arrayOf(ConversationCommands::class.java),
        ) { _, method, _ -> if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else null } as ConversationCommands

        val state = ConversationUiState(
            header = ConversationHeaderUi(
                chatId = CHAT,
                title = "Amara Okafor",
                avatarId = "u-amara",
                peerUserId = "u-amara",
                isGroup = false,
                memberCount = 2,
                online = true,
                lastSeenMillis = null,
                isVerified = true,
                canCall = true,
                disappearingSeconds = null,
                isNoteToSelf = false,
            ),
            quickReaction = QuickReactions.DEFAULTS.first(),
            quickBar = QuickReactions.bar("", emptyList()),
            selfUserId = "me",
        )

        private val lines = listOf(
            false to "Landed! The view over the river is unreal",
            true to "Welcome back 🎉 how was the flight?",
            false to "Smooth. Slept the whole way, for once",
            true to "Dinner tonight? That place by the station with the blue door",
            false to "Yes please. 8 works for me",
            true to "Booked a table for two at 8:00 ✨",
            false to "See you at eight",
        )

        /** Newest first: the timeline is a reverse list, and the day divider closes the day at the top. */
        val timeline: List<TimelineItem> = lines.mapIndexed { i, (outgoing, body) ->
            TimelineItem.Message(message(i, outgoing, body))
        }.reversed() + TimelineItem.DayDivider(NOW.atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay())

        /** Deterministic ULIDs in send order. */
        private fun id(n: Int): String = Ulid.fromBytes(ByteArray(Ulid.BYTES).also { it[5] = 1; it[Ulid.BYTES - 1] = n.toByte() }).toString()

        private fun message(n: Int, outgoing: Boolean, body: String) = MessageUiModel(
            id = id(n + 1),
            chatId = CHAT,
            senderId = if (outgoing) "me" else "u-amara",
            senderName = if (outgoing) null else "Amara",
            isOutgoing = outgoing,
            kind = MessageKind.TEXT,
            body = body,
            markdown = MarkdownParser.parse(body),
            timestampMillis = start + n * 5 * 60_000L,
            tick = if (outgoing) MessageTickStatus.Read else null,
            isFailed = false,
            isEdited = false,
            isRevoked = false,
            forwardCount = 0,
            isStarred = false,
            isViewOnce = false,
            viewOnceConsumed = false,
            isSilent = false,
            expiresAtMillis = null,
            replyTo = null,
            reactions = if (n == 5) persistentListOf(ReactionPillUi("❤️", 1, includesSelf = false, pending = false)) else persistentListOf(),
        )
    }

    private companion object {
        const val NAME = "07_conversation"
    }
}
