package com.aether.feature.home.model

import androidx.compose.runtime.Immutable
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.icon.MessageTickStatus
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

enum class ChatKind { Direct, Group, Channel, NoteToSelf }

/** What the last message was, for the localized preview line. */
enum class PreviewKind {
    Text, Photo, Video, Voice, VideoCircle, Document, Sticker, Gif, Location,
    Contact, Poll, Checklist, Call, Album, Event, StoryReply, Other,
}

/** The row's second line, before localization. */
@Immutable
sealed interface ChatPreview {
    data object Empty : ChatPreview

    data object Deleted : ChatPreview

    /** [sender] is "you" when [fromSelf], a member's name in groups, null in 1:1 chats. */
    data class Message(val kind: PreviewKind, val text: String?, val fromSelf: Boolean, val sender: String?) : ChatPreview

    /** The last row is a timeline notice (a timer or group change) made by [sender], or by the local user. */
    data class Notice(val kind: NoticeKind, val fromSelf: Boolean, val sender: String?) : ChatPreview
}

enum class NoticeKind {
    TimerOn, TimerOff, Created, Added, AddedYou, Removed, Left, RoleChanged, Renamed, IconChanged, DescriptionChanged,
    SafetyNumberChanged, MarkedVerified, MarkedUnverified, MessagePending,
}

enum class ActivityKind { Typing, RecordingVoice, RecordingVideo }

/** Live "typing… / recording…" line that replaces the preview; [actor] is set in groups. */
@Immutable
data class LiveActivity(val kind: ActivityKind, val actor: String?)

@Immutable
data class ChatRowUi(
    val id: String,
    val title: String,
    val avatar: AvatarUiModel,
    val kind: ChatKind,
    val preview: ChatPreview,
    val timeLabel: String,
    val unread: Int,
    val mentions: Int,
    val markedUnread: Boolean,
    val muted: Boolean,
    val pinned: Boolean,
    val draft: String?,
    val activity: LiveActivity?,
    /** Delivery ticks for an outgoing last message. */
    val tick: MessageTickStatus?,
    val archived: Boolean = false,
) {
    val hasUnread: Boolean get() = unread > 0 || markedUnread
}

@Immutable
data class StoryChipUi(val authorId: String, val name: String, val avatar: AvatarUiModel, val isSelf: Boolean, val unseen: Int)

@Immutable
data class HomeUiState(
    val loading: Boolean = true,
    val pinned: ImmutableList<ChatRowUi> = persistentListOf(),
    val chats: ImmutableList<ChatRowUi> = persistentListOf(),
    val stories: ImmutableList<StoryChipUi> = persistentListOf(),
    val archivedCount: Int = 0,
    /** Message requests waiting (All tab only); shown as a row above the chats. */
    val requestCount: Int = 0,
    val totalUnread: Int = 0,
    val self: AvatarUiModel? = null,
    val tab: HomeTab = HomeTab.All,
    val folders: ImmutableList<FolderUi> = persistentListOf(),
    val vault: VaultUi = VaultUi.Locked(),
    val editor: FolderEditorUi? = null,
    val peek: PeekUi? = null,
    /** Chats offered for hiding in the open vault; null while that picker is closed. */
    val vaultPicker: ImmutableList<ChatRowUi>? = null,
) {
    val isEmpty: Boolean get() = !loading && pinned.isEmpty() && chats.isEmpty()

    /** The Vault tab is gated: its rows are only shown once a profile is unlocked. */
    val showsVaultGate: Boolean get() = tab == HomeTab.Vault && vault != VaultUi.Unlocked
}

/** A Home filter pill (Phase 086): five built-in smart tabs, the Vault and the user's custom folders. */
@Immutable
sealed interface HomeTab {
    /** Stable key for saved state and test tags. */
    val key: String

    data object All : HomeTab {
        override val key = "all"
    }

    data object Unread : HomeTab {
        override val key = "unread"
    }

    data object Personal : HomeTab {
        override val key = "personal"
    }

    data object Groups : HomeTab {
        override val key = "groups"
    }

    data object Channels : HomeTab {
        override val key = "channels"
    }

    data object Vault : HomeTab {
        override val key = "vault"
    }

    data class Folder(val id: String) : HomeTab {
        override val key = "folder:$id"
    }

    companion object {
        val BUILT_IN: List<HomeTab> = listOf(All, Unread, Personal, Groups, Channels)

        fun fromKey(key: String?): HomeTab = when {
            key == null -> All
            key.startsWith("folder:") -> Folder(key.removePrefix("folder:"))
            else -> (BUILT_IN + Vault).firstOrNull { it.key == key } ?: All
        }
    }
}

/** Automatic assignment rules of a custom folder; [bit] mirrors `FolderRules` in the database. */
enum class FolderRule(val bit: Int, val includeOnly: Boolean = false) {
    Contacts(1 shl 0),
    NonContacts(1 shl 1),
    Groups(1 shl 2),
    Channels(1 shl 3),
    Muted(1 shl 4),
    Unread(1 shl 5),
    Archived(1 shl 6, includeOnly = true),
    ;

    companion object {
        fun of(mask: Int): ImmutableList<FolderRule> = entries.filter { mask and it.bit != 0 }.toImmutableList()

        fun mask(rules: Collection<FolderRule>): Int = rules.fold(0) { acc, rule -> acc or rule.bit }
    }
}

/** A user-created folder tab. */
@Immutable
data class FolderUi(val id: String, val name: String, val emoji: String?, val include: Int, val exclude: Int)

/** The folder being created ([id] null) or edited. */
@Immutable
data class FolderEditorUi(
    val id: String?,
    val name: String = "",
    val emoji: String = "",
    val include: ImmutableList<FolderRule> = persistentListOf(),
    val exclude: ImmutableList<FolderRule> = persistentListOf(),
) {
    val canSave: Boolean get() = name.isNotBlank() && include.isNotEmpty()

    /** A rule is either included or excluded, never both; Archived can only be included. */
    fun toggleInclude(rule: FolderRule): FolderEditorUi = if (rule in include) {
        copy(include = (include - rule).toImmutableList())
    } else {
        copy(include = (include + rule).sorted().toImmutableList(), exclude = (exclude - rule).toImmutableList())
    }

    fun toggleExclude(rule: FolderRule): FolderEditorUi = when {
        rule.includeOnly -> this
        rule in exclude -> copy(exclude = (exclude - rule).toImmutableList())
        else -> copy(exclude = (exclude + rule).sorted().toImmutableList(), include = (include - rule).toImmutableList())
    }
}

/** What the Vault tab shows: a PIN gate until a profile is unlocked, then that profile's chats. */
@Immutable
sealed interface VaultUi {
    data object NotConfigured : VaultUi

    data class Locked(val error: Boolean = false, val retryAfterSeconds: Long = 0, val busy: Boolean = false) : VaultUi

    data object Unlocked : VaultUi
}

/** Row swipe actions (Phase 087); each toggles, so the same detent undoes itself. */
enum class ChatSwipeAction { ToggleRead, TogglePin, ToggleMute, ToggleArchive }

/**
 * Swipe detents: towards the end edge the first detent toggles read state and the second pins; towards the start
 * edge the first mutes and the second archives. [offset] is positive towards the end edge.
 */
object SwipeDetents {
    const val COUNT = 2

    /** How many detents the drag has crossed, signed by direction (−2…2). */
    fun level(offset: Float, detent: Float): Int {
        if (detent <= 0f) return 0
        val crossed = (kotlin.math.abs(offset) / detent).toInt().coerceAtMost(COUNT)
        return if (offset < 0) -crossed else crossed
    }

    fun actionAt(level: Int): ChatSwipeAction? = when (level) {
        1 -> ChatSwipeAction.ToggleRead
        2 -> ChatSwipeAction.TogglePin
        -1 -> ChatSwipeAction.ToggleMute
        -2 -> ChatSwipeAction.ToggleArchive
        else -> null
    }
}

/** One message in the Quick-Peek preview. */
@Immutable
data class PeekMessageUi(
    val id: String,
    val sender: String?,
    val text: String?,
    val kind: PreviewKind,
    val time: String,
    val outgoing: Boolean,
)

/** Long-press Quick-Peek: the last messages of a chat, read without sending read receipts. */
@Immutable
data class PeekUi(
    val chatId: String,
    val title: String,
    val avatar: AvatarUiModel,
    val messages: ImmutableList<PeekMessageUi>,
    /** Peeked from the open vault: offers taking the chat back out. */
    val inVault: Boolean = false,
)
