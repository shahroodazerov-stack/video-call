package com.aether.feature.chat.model

import androidx.compose.runtime.Immutable
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.feature.chat.markdown.MarkdownBlock
import com.aether.feature.chat.markdown.MarkdownDocument
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** Bubble content family (rendering switch). */
enum class MessageKind {
    TEXT,
    IMAGE,
    VIDEO,
    GIF,
    VOICE_NOTE,
    VIDEO_CIRCLE,
    DOCUMENT,
    ALBUM,
    STICKER,
    LOCATION,
    CONTACT,
    EVENT,
    POLL,
    CHECKLIST,
    SYSTEM,
    CALL_EVENT,
    UNSUPPORTED,
}

@Immutable
data class AttachmentUi(
    val id: String,
    val mimeType: String,
    val fileName: String?,
    val sizeBytes: Long,
    val aspectRatio: Float,
    val durationMs: Long,
    val thumbHash: ThumbHashBytes?,
    val localPath: String?,
    val waveform: ImmutableList<Float>,
    /** 0..1 while uploading/downloading, null when idle or done. */
    val progress: Float?,
    val isUploaded: Boolean,
    val transcription: String?,
    val pageCount: Int?,
    /** The server no longer has the bytes (uploads expire after 30 days) and there is no local copy. */
    val expired: Boolean = false,
)

@Immutable
data class ReplyPreviewUi(val messageId: String, val authorId: String?, val isOwn: Boolean, val snippet: String, val kind: MessageKind)

@Immutable
data class ReactionPillUi(val emoji: String, val count: Int, val includesSelf: Boolean, val pending: Boolean)

@Immutable
data class PollOptionUi(
    val index: Int,
    val text: String,
    val votes: Int,
    val fraction: Float,
    val selectedBySelf: Boolean,
    val isCorrect: Boolean,
)

@Immutable
data class PollUi(
    val pollId: String,
    val question: String,
    val options: ImmutableList<PollOptionUi>,
    val multipleChoice: Boolean,
    val anonymous: Boolean,
    val isQuiz: Boolean,
    val explanation: String?,
    val totalVoters: Int,
    val hasVoted: Boolean,
    val closed: Boolean,
    val isOwn: Boolean,
) {
    /** Results (bars, quiz reveal) show once the user voted, the poll closed, or for the poll's creator. */
    val showResults: Boolean get() = hasVoted || closed || isOwn
}

@Immutable
data class ChecklistItemUi(val id: String, val text: String, val checked: Boolean, val checkedBy: String?, val pending: Boolean)

@Immutable
data class ChecklistUi(val title: String, val items: ImmutableList<ChecklistItemUi>) {
    val done: Int get() = items.count { it.checked }
}

@Immutable
data class LocationUi(
    val latitude: Double,
    val longitude: Double,
    val label: String?,
    val address: String?,
    val isLive: Boolean,
    /** On-device map preview (a local file), when rendered. */
    val previewPath: String? = null,
)

@Immutable
data class EventUi(val title: String, val whenText: String, val location: String?)

@Immutable
data class ContactUi(val displayName: String, val phoneNumbers: ImmutableList<String>, val aetherUserId: String?)

@Immutable
data class LinkPreviewUi(
    val url: String,
    val title: String?,
    val description: String?,
    val siteName: String?,
    val thumbHash: ThumbHashBytes?,
)

/** A "disappearing messages changed" notice; [seconds] is `null` when the timer was turned off. */
@Immutable
data class TimerNoticeUi(val seconds: Long?)

enum class SecurityNoticeKind { CHANGED, VERIFIED, UNVERIFIED }

/** "Your safety number with X changed" ([wasVerified]: the old key had been verified) or the user's own (un)verifying. */
@Immutable
data class SecurityNoticeUi(val kind: SecurityNoticeKind, val wasVerified: Boolean = false)

/** What a group notice records (the chat timeline's centred line). */
enum class GroupNoticeKind { CREATED, ADDED, REMOVED, LEFT, ROLE_CHANGED, RENAMED, ICON_CHANGED, DESCRIPTION_CHANGED }

enum class NoticeRole { OWNER, ADMIN, MODERATOR, MEMBER }

/** A member a notice names: the local user reads as "you". [name] is filled in when the timeline is paged. */
@Immutable
data class NoticeTarget(val userId: String, val isSelf: Boolean, val name: String)

/** A group change notice; [role] is set for [GroupNoticeKind.ROLE_CHANGED], [text] (the new name) for RENAMED. */
@Immutable
data class GroupNoticeUi(
    val kind: GroupNoticeKind,
    val targets: ImmutableList<NoticeTarget> = persistentListOf(),
    val role: NoticeRole? = null,
    val text: String? = null,
)

/** Everything one bubble renders, mapped off the main thread from Room rows (paging transform). */
@Immutable
data class MessageUiModel(
    val id: String,
    val chatId: String,
    val senderId: String?,
    val senderName: String?,
    val isOutgoing: Boolean,
    val kind: MessageKind,
    val body: String?,
    val markdown: MarkdownDocument,
    val timestampMillis: Long,
    val tick: MessageTickStatus?,
    val isFailed: Boolean,
    val isEdited: Boolean,
    val isRevoked: Boolean,
    val forwardCount: Int,
    val isStarred: Boolean,
    val isViewOnce: Boolean,
    val viewOnceConsumed: Boolean,
    val isSilent: Boolean,
    val expiresAtMillis: Long?,
    val replyTo: ReplyPreviewUi?,
    val attachments: ImmutableList<AttachmentUi> = persistentListOf(),
    val reactions: ImmutableList<ReactionPillUi> = persistentListOf(),
    val poll: PollUi? = null,
    val checklist: ChecklistUi? = null,
    val location: LocationUi? = null,
    val contact: ContactUi? = null,
    val event: EventUi? = null,
    val linkPreview: LinkPreviewUi? = null,
    val threadReplyCount: Int = 0,
    val canEdit: Boolean = false,
    val timerNotice: TimerNoticeUi? = null,
    val groupNotice: GroupNoticeUi? = null,
    val securityNotice: SecurityNoticeUi? = null,
    /** Stands in for a message that could not be decrypted and was asked for again. */
    val isPendingNotice: Boolean = false,
    /** Deleted for everyone by a group admin, not by its author. */
    val isRevokedByAdmin: Boolean = false,
) {
    val isForwarded: Boolean get() = forwardCount > 0
    val isFrequentlyForwarded: Boolean get() = forwardCount >= FREQUENT_FORWARD

    /** Text copied by "Copy" (markdown markers stripped). */
    val copyableText: String?
        get() = body?.let { raw -> markdown.blocks.takeIf { it.isNotEmpty() }?.let { MarkdownPlain.of(markdown) } ?: raw }

    companion object {
        const val FREQUENT_FORWARD = 5
    }
}

/** Rows of the reverse timeline: messages plus day and unread dividers inserted between pages. */
@Immutable
sealed interface TimelineItem {
    val key: String

    /**
     * Slot-reuse class for the lazy timeline: only rows that compose the same structure share it, so scrolling a
     * bubble into a slot last used by a centred notice (or a divider) composes fresh instead of diffing two trees.
     */
    val contentType: Int

    data class Message(val message: MessageUiModel) : TimelineItem {
        override val key: String get() = message.id
        override val contentType: Int get() = if (message.kind == MessageKind.SYSTEM) TYPE_NOTICE else TYPE_BUBBLE
    }

    /** First row of a calendar day (in reverse layout it renders above that day's messages). */
    data class DayDivider(val epochDay: Long) : TimelineItem {
        override val key: String get() = "day-$epochDay"
        override val contentType: Int get() = TYPE_DAY
    }

    data class UnreadDivider(val count: Int) : TimelineItem {
        override val key: String get() = UNREAD_KEY
        override val contentType: Int get() = TYPE_UNREAD
    }

    companion object {
        const val UNREAD_KEY = "unread-divider"
        private const val TYPE_BUBBLE = 0
        private const val TYPE_NOTICE = 1
        private const val TYPE_DAY = 2
        private const val TYPE_UNREAD = 3
    }
}

/** Flattens a parsed document back to plain text (for copy and notifications). */
object MarkdownPlain {
    fun of(document: MarkdownDocument): String = document.blocks.joinToString("\n") { block ->
        when (block) {
            is MarkdownBlock.Paragraph -> block.content.text
            is MarkdownBlock.Quote -> block.content.text
            is MarkdownBlock.CodeBlock -> block.code
        }
    }
}
