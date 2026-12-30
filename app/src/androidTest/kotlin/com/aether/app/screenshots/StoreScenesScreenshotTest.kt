package com.aether.app.screenshots

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallTelemetry
import com.aether.core.webrtc.session.CallUiState
import com.aether.feature.calls.active.ActiveCallActions
import com.aether.feature.calls.active.ActiveCallScreen
import com.aether.feature.calls.active.CallScreenMapper
import com.aether.feature.calls.group.GroupCallActions
import com.aether.feature.calls.group.GroupCallScreen
import com.aether.feature.calls.group.GroupCallUiModel
import com.aether.feature.calls.group.GroupTileUi
import com.aether.feature.calls.group.ReactionUi
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.HomeUiState
import com.aether.feature.home.model.LiveActivity
import com.aether.feature.home.model.PreviewKind
import com.aether.feature.home.model.StoryChipUi
import com.aether.feature.home.ui.HomeActions
import com.aether.feature.home.ui.HomeScreen
import com.aether.feature.settings.root.SettingsProfileUi
import com.aether.feature.settings.root.SettingsRootScreen
import com.aether.feature.settings.root.SettingsRootUiState
import com.aether.feature.stories.common.StoryCardStyle
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.viewer.SlideKind
import com.aether.feature.stories.viewer.StorySlideUi
import com.aether.feature.stories.viewer.StoryViewerActions
import com.aether.feature.stories.viewer.StoryViewerScreen
import com.aether.feature.stories.viewer.StoryViewerUiState
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Store screenshots of the shipped screens, rendered on the device with its real GPU, fonts and density.
 *
 * The screens are the production composables (`HomeScreen`, `ActiveCallScreen`, `GroupCallScreen`,
 * `StoryViewerScreen`, `SettingsRootScreen`) fed with fixed sample UI state, because a store run has no account and
 * no backend to fill them. The sample people and messages below exist only in this test source set.
 */
@RunWith(AndroidJUnit4::class)
class StoreScenesScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private fun shoot(name: String, palette: AetherPalette = AetherPalette.Night, content: @Composable () -> Unit) {
        rule.setContent { AetherTheme(palette = palette, content = content) }
        rule.waitForIdle()
        assertTrue(StoreScreenshots.capture(name).length() > 0)
    }

    @Test
    fun home() = shoot("02_home") { HomeScreen(Samples.home, Samples.homeActions) }

    @Test
    fun voiceCall() = shoot("03_voice_call") {
        ActiveCallScreen(CallScreenMapper.map(Samples.voiceCall, Samples.CONNECTED_AT + Samples.CALL_ELAPSED_MILLIS), ActiveCallActions())
    }

    @Test
    fun groupCall() = shoot("04_group_call") {
        BoxWithConstraints {
            val width = with(LocalDensity.current) { maxWidth.roundToPx() }
            GroupCallScreen(Samples.groupCall(width), GroupCallActions())
        }
    }

    @Test
    fun story() = shoot("05_story") { StoryViewerScreen(Samples.story, StoryViewerActions()) }

    @Test
    fun settings() = shoot("06_settings", AetherPalette.Day) {
        SettingsRootScreen(Samples.settings, onNavigate = {}, onBack = {})
    }

    private object Samples {
        const val CONNECTED_AT = 1_700_000_000_000L
        const val CALL_ELAPSED_MILLIS = 252_000L
        private const val TILE_GAP_PX = 8
        private const val TILE_ASPECT = 1.375f

        private fun row(
            id: String,
            title: String,
            preview: ChatPreview,
            time: String,
            unread: Int = 0,
            pinned: Boolean = false,
            kind: ChatKind = ChatKind.Direct,
            activity: LiveActivity? = null,
            tick: MessageTickStatus? = null,
        ) = ChatRowUi(
            id = id,
            title = title,
            avatar = AvatarUiModel(id = id, displayName = title),
            kind = kind,
            preview = preview,
            timeLabel = time,
            unread = unread,
            mentions = 0,
            markedUnread = false,
            muted = false,
            pinned = pinned,
            draft = null,
            activity = activity,
            tick = tick,
        )

        private fun text(body: String, fromSelf: Boolean = false, sender: String? = null) =
            ChatPreview.Message(PreviewKind.Text, body, fromSelf = fromSelf, sender = sender)

        private fun story(id: String, name: String, fullName: String, unseen: Int) = StoryChipUi(
            id,
            name,
            AvatarUiModel(id, fullName, story = if (unseen > 0) StoryRingState.Unseen else StoryRingState.Seen),
            isSelf = false,
            unseen = unseen,
        )

        val home = HomeUiState(
            loading = false,
            pinned = persistentListOf(
                row(
                    "c-amara",
                    "Amara Okafor",
                    text("See you at eight"),
                    "18:42",
                    unread = 2,
                    pinned = true,
                    activity = LiveActivity(ActivityKind.Typing, null),
                ),
                row(
                    "c-trip",
                    "Lisbon trip",
                    ChatPreview.Message(PreviewKind.Photo, "Tram 28", fromSelf = false, sender = "Chen"),
                    "17:05",
                    unread = 5,
                    pinned = true,
                    kind = ChatKind.Group,
                ),
            ),
            chats = persistentListOf(
                row("c-bjorn", "Björn Lindqvist", text("Sent the files", fromSelf = true), "16:20", tick = MessageTickStatus.Read),
                row("c-dalia", "Dalia Haddad", ChatPreview.Message(PreviewKind.Voice, null, fromSelf = false, sender = null), "Tue", 1),
                row("c-studio", "Design studio", text("New palette is live", sender = "Mei"), "Mon", kind = ChatKind.Group),
                row("c-radio", "Night radio", text("Tonight's set list"), "Sun", kind = ChatKind.Channel),
            ),
            stories = persistentListOf(
                story("u-amara", "Amara", "Amara Okafor", unseen = 2),
                story("u-chen", "Chen", "Chen Wei", unseen = 1),
                story("u-bjorn", "Björn", "Björn Lindqvist", unseen = 0),
            ),
            archivedCount = 3,
            totalUnread = 8,
            self = AvatarUiModel(id = "me", displayName = "Me"),
        )

        val homeActions = HomeActions(
            onOpenChat = {},
            onSearch = {},
            onAddContact = {},
            onSettings = {},
            onMyStory = {},
            onOpenStory = {},
            onArchived = {},
        )

        val voiceCall = CallUiState(
            callId = "store-call",
            peer = CallPeer(ByteArray(16) { (it + 1).toByte() }, "Amara Okafor"),
            direction = CallDirectionKind.OUTGOING,
            phase = CallPhase.CONNECTED,
            videoCall = false,
            localVideoEnabled = false,
            remoteVideoActive = false,
            audioRoute = AudioRoute.EARPIECE,
            availableAudioRoutes = persistentListOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            connectedAtMillis = CONNECTED_AT,
            telemetry = CallTelemetry("opus", null, 780, 12f, 8, 8, relayed = true, signalBars = 1),
        )

        /** A 2×2 grid laid out for the device's width, as `GroupLayoutPlanner` would place it. */
        fun groupCall(widthPx: Int): GroupCallUiModel {
            val w = (widthPx - TILE_GAP_PX) / 2
            val h = (w * TILE_ASPECT).toInt()
            val second = w + TILE_GAP_PX
            val below = h + TILE_GAP_PX
            return GroupCallUiModel(
                phase = GroupCallPhase.CONNECTED,
                title = "Lisbon trip",
                mode = GroupLayoutMode.GRID,
                tiles = persistentListOf(
                    GroupTileUi("a", "Me", isLocal = true, x = 0, y = 0, width = w, height = h, micOn = false),
                    GroupTileUi("b", "Amara Okafor", isLocal = false, x = second, y = 0, width = w, height = h, glow = 0.8f),
                    GroupTileUi("c", "Chen Wei", isLocal = false, x = 0, y = below, width = w, height = h, handRaised = true),
                    GroupTileUi("d", "Dalia Haddad", isLocal = false, x = second, y = below, width = w, height = h),
                ),
                participantCount = 4,
                reactions = persistentListOf(ReactionUi(1, "🎉", "Amara Okafor")),
            )
        }

        val story = StoryViewerUiState(
            loading = false,
            authorId = "u-amara",
            author = AvatarUiModel("u-amara", "Amara Okafor"),
            isOwn = false,
            slides = persistentListOf(
                StorySlideUi(
                    id = "s-1",
                    kind = SlideKind.TextCard,
                    text = "Landed in Lisbon. Pastéis de nata at 7am, no regrets.",
                    style = StoryCardStyle(StoryFont.Serif, StoryGradient.Pomegranate.colors),
                    imagePath = null,
                    isPreview = false,
                    thumbHash = null,
                    minutesAgo = 42,
                    durationMs = 5_000,
                    viewCount = 0,
                ),
            ),
            index = 0,
            paused = true,
        )

        val settings = SettingsRootUiState(
            SettingsProfileUi(id = "me", displayName = "Amara Okafor", about = "Somewhere with 2G", username = "amara"),
        )
    }
}
