package com.aether.feature.chat.conversation

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.sync.chat.ChatActivity
import com.aether.core.sync.chat.ReadOnlyReason
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.ReplyPreviewUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf

/** Frosted header contents (Phase 089 / 095). */
@Immutable
data class ConversationHeaderUi(
    val chatId: String,
    val title: String,
    val avatarId: String,
    val peerUserId: String?,
    val groupId: String? = null,
    val isGroup: Boolean,
    val memberCount: Int,
    val online: Boolean,
    val lastSeenMillis: Long?,
    /** Display name (or empty for 1:1) → activity of everyone currently typing/recording. */
    val activities: ImmutableMap<String, ChatActivity> = persistentMapOf(),
    val isVerified: Boolean,
    val canCall: Boolean,
    val disappearingSeconds: Long?,
    val isNoteToSelf: Boolean,
    /** The peer's key changed after it had been verified: sends wait until the user accepts the new safety number. */
    val keyChangePending: Boolean = false,
    /** This 1:1 peer is blocked: the composer is replaced by an unblock prompt. */
    val isBlocked: Boolean = false,
    /** A message request from a non-contact: Accept / Block / Delete replace the composer. */
    val isRequest: Boolean = false,
    /** A broadcast list: every message goes to each of the [memberCount] recipients separately. */
    val isBroadcast: Boolean = false,
    /** This account may delete other people's messages for everyone. */
    val canModerate: Boolean = false,
    val isChannel: Boolean = false,
    /** Set when this account may read but not write here: a note replaces the composer. */
    val readOnly: ReadOnlyReason? = null,
)

@Immutable
data class PinnedUi(val messageId: String, val snippet: String, val kind: MessageKind)

/** The message being edited (Phase 101). */
@Immutable
data class EditingUi(val messageId: String, val originalText: String)

@Immutable
data class ComposerLinkUi(val url: String, val title: String)

@Immutable
data class MentionUi(val userId: String, val name: String)

@Immutable
data class ComposerUi(
    val text: String = "",
    val replyTo: ReplyPreviewUi? = null,
    val editing: EditingUi? = null,
    val scheduledCount: Int = 0,
    val linkPreview: ComposerLinkUi? = null,
    val mentions: ImmutableList<MentionUi> = persistentListOf(),
    /** Changes when a mention was inserted, so the field moves the cursor behind it. */
    val mentionsInserted: Int = 0,
) {
    val canSend: Boolean get() = text.isNotBlank()
}

/** One reactor in the "who reacted" sheet (Phase 094). */
@Immutable
data class ReactorUi(val userId: String, val name: String, val emoji: String, val isSelf: Boolean)

/** One recipient in the message info sheet; [atMillis] is when they reached that state. */
@Immutable
data class ReceiptUi(val userId: String, val name: String, val read: Boolean, val atMillis: Long)

/** One voter in the poll breakdown sheet (Phase 107). */
@Immutable
data class VoterUi(val userId: String, val name: String, val optionIndex: Int)

/** A superseded version in the edit history sheet (Phase 101). */
@Immutable
data class EditVersionUi(val version: Int, val text: String, val editedAtMillis: Long)

@Immutable
data class ConversationUiState(
    val header: ConversationHeaderUi? = null,
    val pinned: ImmutableList<PinnedUi> = persistentListOf(),
    val composer: ComposerUi = ComposerUi(),
    val selection: ImmutableSet<String> = persistentSetOf(),
    val quickReaction: String = "",
    /** The six emojis of the long-press reaction bar. */
    val quickBar: ImmutableList<String> = persistentListOf(),
    val recentEmoji: ImmutableList<String> = persistentListOf(),
    val isOffline: Boolean = false,
    val unreadCount: Int = 0,
    val highlightedMessageId: String? = null,
    val selfUserId: String = "",
    /** Thread root id → avatar ids of its most recent repliers (Phase 106). */
    val threadParticipants: ImmutableMap<String, ImmutableList<String>> = persistentMapOf(),
    /** The view-once message open in the secure viewer (Phase 103). */
    val viewOnce: MessageUiModel? = null,
) {
    val isSelecting: Boolean get() = selection.isNotEmpty()
}

/** One-shot UI effects. */
sealed interface ConversationEffect {
    data class ScrollToMessage(val messageId: String) : ConversationEffect

    data class ShowMessage(@StringRes val text: Int) : ConversationEffect

    data class Navigate(val destination: AetherDestination) : ConversationEffect

    data class CopyText(val text: String) : ConversationEffect

    data class ShareText(val text: String) : ConversationEffect

    data object MessageSent : ConversationEffect

    /** The chat is gone (a deleted or blocked message request): leave the screen. */
    data object Close : ConversationEffect
}
