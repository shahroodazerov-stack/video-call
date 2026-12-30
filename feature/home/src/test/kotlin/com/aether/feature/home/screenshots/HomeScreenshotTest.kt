package com.aether.feature.home.screenshots

import androidx.compose.ui.test.junit4.createComposeRule
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.FolderRule
import com.aether.feature.home.model.FolderUi
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.HomeUiState
import com.aether.feature.home.model.LiveActivity
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PeekUi
import com.aether.feature.home.model.PreviewKind
import com.aether.feature.home.model.StoryChipUi
import com.aether.feature.home.model.VaultUi
import com.aether.feature.home.testing.HomeSamples
import com.aether.feature.home.testing.SnapshotVariant
import com.aether.feature.home.testing.captureVariant
import com.aether.feature.home.ui.HomeScreen
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private object PersianHomeFixtures {
    private val sara = HomeSamples.row(
        "c-sara",
        "سارا امینی",
        preview = ChatPreview.Message(PreviewKind.Text, "ساعت هشت می‌بینمت", fromSelf = false, sender = null),
        time = "۱۸:۴۲",
        unread = 3,
        pinned = true,
        activity = LiveActivity(ActivityKind.Typing, null),
    )
    private val design = HomeSamples.row(
        "c-design",
        "گروه طراحی",
        preview = ChatPreview.Message(PreviewKind.Photo, "رنگ‌بندی تازه", fromSelf = false, sender = "نگار"),
        time = "۱۷:۰۵",
        kind = ChatKind.Group,
        pinned = true,
        mentions = 1,
        unread = 12,
    )
    private val negar = HomeSamples.row(
        "c-negar",
        "نگار بهرامی",
        preview = ChatPreview.Message(PreviewKind.Text, "فرستادم.", fromSelf = true, sender = null),
        time = "سه‌شنبه",
        tick = MessageTickStatus.Read,
    )
    private val arash = HomeSamples.row(
        "c-arash",
        "آرش نادری",
        time = "دوشنبه",
        draft = "می‌توانیم تماس را جابه‌جا کنیم",
    )
    private val channel = HomeSamples.row(
        "c-channel",
        "آوای شبانه",
        preview = ChatPreview.Message(PreviewKind.Voice, null, fromSelf = false, sender = null),
        time = "۱۴۰۵/۰۹/۱۲",
        muted = true,
        unread = 99,
        kind = ChatKind.Channel,
    )
    private val maryam = HomeSamples.row(
        "c-maryam",
        "مریم کاظمی",
        activity = LiveActivity(ActivityKind.RecordingVoice, null),
        time = "یکشنبه",
    )
    private val deleted = HomeSamples.row("c-deleted", "کیانا راد", preview = ChatPreview.Deleted, time = "شنبه")
    private val selfAvatar = AvatarUiModel(id = "me", displayName = "من")
    private val folders = persistentListOf(
        FolderUi("f-work", "کار", "💼", FolderRule.Groups.bit, FolderRule.Muted.bit),
        FolderUi("f-family", "خانواده", null, FolderRule.Contacts.bit, 0),
    )

    val populated = HomeUiState(
        loading = false,
        pinned = persistentListOf(sara, design),
        chats = persistentListOf(negar, arash, maryam, channel, deleted),
        stories = persistentListOf(
            StoryChipUi(
                "u-sara",
                "سارا",
                AvatarUiModel("u-sara", "سارا امینی", story = StoryRingState.Unseen),
                isSelf = false,
                unseen = 2,
            ),
            StoryChipUi(
                "u-negar",
                "نگار",
                AvatarUiModel("u-negar", "نگار بهرامی", story = StoryRingState.Seen),
                isSelf = false,
                unseen = 0,
            ),
        ),
        archivedCount = 4,
        totalUnread = 114,
        self = selfAvatar,
    )

    val empty = HomeUiState(loading = false, self = selfAvatar)

    val groupsTab = HomeUiState(
        loading = false,
        chats = persistentListOf(design.copy(pinned = false), channel.copy(kind = ChatKind.Group, title = "باشگاه کتاب")),
        tab = HomeTab.Groups,
        folders = folders,
    )

    val vaultLocked = HomeUiState(
        loading = false,
        tab = HomeTab.Vault,
        folders = folders,
        vault = VaultUi.Locked(error = true, retryAfterSeconds = 30),
    )

    val peeking = populated.copy(
        peek = PeekUi(
            "c-sara",
            "سارا امینی",
            sara.avatar,
            persistentListOf(
                PeekMessageUi("p1", "سارا", "بعدازظهر وقت داری؟", PreviewKind.Text, "۱۸:۳۰", outgoing = false),
                PeekMessageUi("p2", null, "بعد از ساعت شش", PreviewKind.Text, "۱۸:۳۱", outgoing = true),
                PeekMessageUi("p3", "سارا", null, PreviewKind.Photo, "۱۸:۴۰", outgoing = false),
                PeekMessageUi("p4", "سارا", "فردا ساعت پنج چای بخوریم؟", PreviewKind.Text, "۱۸:۴۲", outgoing = false),
            ),
        ),
    )
}

enum class HomeSample(val state: HomeUiState) {
    Populated(PersianHomeFixtures.populated),
    Empty(PersianHomeFixtures.empty),
    GroupsTab(PersianHomeFixtures.groupsTab),
    VaultLocked(PersianHomeFixtures.vaultLocked),
    QuickPeek(PersianHomeFixtures.peeking),
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class HomeScreenshotTest(private val sample: HomeSample, private val variant: SnapshotVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() = rule.captureVariant(variant, "src/test/snapshots/${variant.name}/Home_${sample.name}.png") {
        HomeScreen(sample.state, HomeSamples.actions())
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> = HomeSample.entries.flatMap { s -> SnapshotVariant.entries.map { arrayOf(s, it) } }
    }
}
