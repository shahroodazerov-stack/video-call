package com.aether.feature.chat.testing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherWallpaper
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.feature.chat.conversation.ConversationActions
import com.aether.feature.chat.conversation.ConversationHeaderUi
import com.aether.feature.chat.conversation.ConversationScreen
import com.aether.feature.chat.conversation.ConversationUiState
import com.aether.feature.chat.emoji.QuickReactions
import com.aether.feature.chat.model.TimelineItem
import java.time.Instant
import kotlinx.coroutines.flow.flowOf

val sampleHeader = ConversationHeaderUi(
    chatId = CHAT,
    title = "Alice",
    avatarId = "alice",
    peerUserId = "alice",
    isGroup = false,
    memberCount = 2,
    online = true,
    lastSeenMillis = null,
    isVerified = true,
    canCall = true,
    disappearingSeconds = null,
    isNoteToSelf = false,
)

val baseState = ConversationUiState(
    header = sampleHeader,
    quickReaction = QuickReactions.DEFAULTS.first(),
    quickBar = QuickReactions.bar("", emptyList()),
)

/** Renders [ConversationScreen] over static timeline rows with recording commands. */
@Composable
fun ConversationUnderTest(
    state: ConversationUiState,
    rows: List<TimelineItem>,
    commands: RecordingCommands,
    navigated: MutableList<AetherDestination> = mutableListOf(),
    now: Instant = Instant.parse("2026-05-01T10:00:00Z"),
    palette: AetherPalette = AetherPalette.Night,
) {
    AetherTheme(palette = palette) {
        // Low-power wallpaper keeps the mesh static so Compose can reach idle between test steps.
        CompositionLocalProvider(LocalAetherWallpaper provides WallpaperSettings(lowPower = true)) {
            ConversationContent(state, rows, commands, navigated, now)
        }
    }
}

@Composable
private fun ConversationContent(
    state: ConversationUiState,
    rows: List<TimelineItem>,
    commands: RecordingCommands,
    navigated: MutableList<AetherDestination>,
    now: Instant,
) {
    val items = remember(rows) { flowOf(PagingData.from(rows)) }.collectAsLazyPagingItems()
    ConversationScreen(
        state = state,
        items = items,
        emojiCatalog = null,
        actions = ConversationActions(commands, onBack = {}, onNavigate = { navigated += it }, now = { now }),
    )
}
