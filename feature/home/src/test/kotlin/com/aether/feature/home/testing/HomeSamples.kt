package com.aether.feature.home.testing

import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.FolderEditorUi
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
import com.aether.feature.home.ui.HomeActions
import com.aether.feature.home.ui.HomeEvents
import kotlinx.collections.immutable.persistentListOf

object HomeSamples {
    fun row(
        id: String,
        title: String,
        preview: ChatPreview = ChatPreview.Message(PreviewKind.Text, "See you at eight", fromSelf = false, sender = null),
        time: String = "18:42",
        unread: Int = 0,
        pinned: Boolean = false,
        kind: ChatKind = ChatKind.Direct,
        draft: String? = null,
        activity: LiveActivity? = null,
        tick: MessageTickStatus? = null,
        muted: Boolean = false,
        mentions: Int = 0,
    ) = ChatRowUi(
        id = id,
        title = title,
        avatar = AvatarUiModel(id = id, displayName = title),
        kind = kind,
        preview = preview,
        timeLabel = time,
        unread = unread,
        mentions = mentions,
        markedUnread = false,
        muted = muted,
        pinned = pinned,
        draft = draft,
        activity = activity,
        tick = tick,
    )

    val ada = row("c-ada", "Ada Lovelace", unread = 3, pinned = true, activity = LiveActivity(ActivityKind.Typing, null))
    val design = row(
        "c-design",
        "Design crew",
        preview = ChatPreview.Message(PreviewKind.Photo, "New palette", fromSelf = false, sender = "Grace"),
        time = "17:05",
        kind = ChatKind.Group,
        pinned = true,
        mentions = 1,
        unread = 12,
    )
    val grace = row(
        "c-grace",
        "Grace Hopper",
        preview = ChatPreview.Message(PreviewKind.Text, "Shipped it.", fromSelf = true, sender = null),
        time = "Tue",
        tick = MessageTickStatus.Read,
    )
    val linus = row("c-linus", "Linus", time = "Mon", draft = "Can we move the call to")
    val radio = row(
        "c-radio",
        "Night radio",
        preview = ChatPreview.Message(PreviewKind.Voice, null, fromSelf = false, sender = null),
        time = "12/09/26",
        muted = true,
        unread = 99,
        kind = ChatKind.Channel,
    )
    val margaret = row("c-margaret", "Margaret", activity = LiveActivity(ActivityKind.RecordingVoice, null), time = "Sun")
    val deleted = row("c-deleted", "Katherine", preview = ChatPreview.Deleted, time = "Sat")

    private val me = AvatarUiModel(id = "me", displayName = "Me")

    val populated = HomeUiState(
        loading = false,
        pinned = persistentListOf(ada, design),
        chats = persistentListOf(grace, linus, margaret, radio, deleted),
        stories = persistentListOf(
            StoryChipUi("u-ada", "Ada", AvatarUiModel("u-ada", "Ada Lovelace", story = StoryRingState.Unseen), isSelf = false, unseen = 2),
            StoryChipUi(
                "u-grace",
                "Grace",
                AvatarUiModel("u-grace", "Grace Hopper", story = StoryRingState.Seen),
                isSelf = false,
                unseen = 0,
            ),
        ),
        archivedCount = 4,
        totalUnread = 114,
        self = me,
    )

    val empty = HomeUiState(loading = false, self = me)

    val folders = persistentListOf(
        FolderUi("f-work", "Work", "💼", FolderRule.Groups.bit, FolderRule.Muted.bit),
        FolderUi("f-family", "Family", null, FolderRule.Contacts.bit, 0),
    )

    /** The Groups tab with two custom folders. */
    val groupsTab = HomeUiState(
        loading = false,
        chats = persistentListOf(design.copy(pinned = false), radio.copy(kind = ChatKind.Group, title = "Book club")),
        tab = HomeTab.Groups,
        folders = folders,
    )

    val vaultLocked = HomeUiState(
        loading = false,
        tab = HomeTab.Vault,
        folders = folders,
        vault = VaultUi.Locked(error = true, retryAfterSeconds = 30),
    )

    val vaultNew = vaultLocked.copy(vault = VaultUi.NotConfigured)

    val editing = groupsTab.copy(
        editor = FolderEditorUi("f-work", "Work", "💼", persistentListOf(FolderRule.Groups), persistentListOf(FolderRule.Muted)),
    )

    val peeking = populated.copy(
        peek = PeekUi(
            "c-ada",
            "Ada Lovelace",
            ada.avatar,
            persistentListOf(
                PeekMessageUi("p1", "Ada", "Are you around later?", PreviewKind.Text, "18:30", outgoing = false),
                PeekMessageUi("p2", null, "After six", PreviewKind.Text, "18:31", outgoing = true),
                PeekMessageUi("p3", "Ada", null, PreviewKind.Photo, "18:40", outgoing = false),
                PeekMessageUi("p4", "Ada", "Tea at five tomorrow then?", PreviewKind.Text, "18:42", outgoing = false),
            ),
        ),
    )

    fun events(log: MutableList<String>) = HomeEvents(
        onSelectTab = { log += "tab:${it.key}" },
        onNewFolder = { log += "new" },
        onEditFolder = { log += "edit:$it" },
        onEditorChange = { log += "editor:${it.name}:${it.include.joinToString("+")}:${it.exclude.joinToString("+")}" },
        onSaveFolder = { log += "save" },
        onDeleteFolder = { log += "delete" },
        onDismissEditor = { log += "dismiss" },
        onVaultPin = { log += "pin:$it" },
        onLockVault = { log += "lock" },
        onSwipe = { id, action -> log += "swipe:$id:$action" },
        onPeek = { log += "peek:$it" },
        onClosePeek = { log += "close-peek" },
        onAddToVault = { log += "vault-add" },
        onCloseVaultPicker = { log += "vault-picker-close" },
        onMoveToVault = { log += "vault-move:${it.joinToString("+")}" },
        onRemoveFromVault = { log += "unvault:$it" },
    )

    fun actions(log: MutableList<String> = mutableListOf()) = HomeActions(
        onOpenChat = { log += "chat:$it" },
        onSearch = { log += "search" },
        onAddContact = { log += "add" },
        onNewGroup = { log += "new-group" },
        onStarred = { log += "starred" },
        onLinkedDevices = { log += "linked" },
        onCalls = { log += "calls" },
        onAllStories = { log += "all-stories" },
        onSettings = { log += "settings" },
        onMyStory = { log += "my-story" },
        onOpenStory = { log += "story:$it" },
        onArchived = { log += "archived" },
    )
}
