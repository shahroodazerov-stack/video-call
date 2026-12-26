package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.AttachmentKind
import java.time.Duration
import java.time.Instant

/** Header data of one conversation: the chat row plus its counterpart (1:1) or group. */
data class ChatSnapshot(
    val chat: ChatEntity,
    val peer: UserEntity?,
    val group: GroupEntity?,
    val memberCount: Int,
    /** This account is an admin of the group: it may delete anyone's message for everyone. */
    val canModerate: Boolean = false,
    /** Why this account cannot write here, or null when it can. */
    val readOnly: ReadOnlyReason? = null,
)

enum class ReadOnlyReason { NOT_A_MEMBER, ADMINS_ONLY }

class OutgoingLinkPreview(
    val url: String,
    val title: String?,
    val description: String?,
    val thumbHash: ByteArray?,
)

/** What the user composed. Each variant maps to one message type. */
sealed interface OutgoingContent {
    /** [mentions] use offsets into [text] as typed (see [Mentions.forBody]). */
    data class Text(
        val text: String,
        val mentions: List<OutgoingMention> = emptyList(),
        /** Card for a link in [text], fetched by the sender so that recipients never contact the site. */
        val preview: OutgoingLinkPreview? = null,
    ) : OutgoingContent

    /** Media already prepared (transcoded) on disk; uploads start once the rows exist. */
    data class Media(val attachments: List<PreparedAttachment>, val caption: String? = null) : OutgoingContent {
        init {
            require(attachments.isNotEmpty()) { "media message without attachments" }
        }
    }

    data class Location(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float? = null,
        val label: String? = null,
        val address: String? = null,
        /** Non-null starts a live share that the sender keeps updating until this instant (Phase 115). */
        val liveUntil: Instant? = null,
        /** Locally rendered map thumbnail for the sender's own bubble. */
        val mapThumbnailPath: String? = null,
    ) : OutgoingContent

    data class Contact(
        val displayName: String,
        val phoneNumbers: List<String>,
        val emails: List<String> = emptyList(),
        val aetherUserId: String? = null,
        val organization: String? = null,
    ) : OutgoingContent

    data class Poll(
        val question: String,
        val options: List<String>,
        val multipleChoice: Boolean = false,
        val anonymous: Boolean = false,
        /** Quiz mode when non-null: index of the correct option, revealed after voting. */
        val correctOptionIndex: Int? = null,
        val explanation: String? = null,
    ) : OutgoingContent {
        init {
            require(options.size >= 2) { "a poll needs at least two options" }
            require(correctOptionIndex == null || correctOptionIndex in options.indices) { "quiz answer out of range" }
        }
    }

    data class Checklist(val title: String, val items: List<String>) : OutgoingContent

    /** A calendar invite (Phase 116); the message body is the event's RFC 5545 text. */
    data class Event(val event: com.aether.core.sync.share.CalendarEvent) : OutgoingContent
}

/** A transcoded file ready to become an attachment row. Byte arrays are copied into immutable storage. */
class PreparedAttachment(
    val kind: AttachmentKind,
    val mimeType: String,
    val localPath: String,
    val sizeBytes: Long,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val thumbHash: ByteArray? = null,
    val waveform: ByteArray? = null,
    val fileName: String? = null,
    val pageCount: Int? = null,
    val microPreviewPath: String? = null,
    val isHd: Boolean = false,
)

/** Per-send options from the composer (reply, thread, Send Silently, Schedule Send, view-once). */
data class SendOptions(
    val replyToMessageId: Ulid? = null,
    val threadRootId: Ulid? = null,
    val silent: Boolean = false,
    val scheduleAt: Instant? = null,
    val viewOnce: Boolean = false,
)

/** Result of a send: the new message id and the attachments that still need uploading. */
data class SendResult(val messageId: Ulid, val pendingUploads: List<Ulid> = emptyList())

enum class EditResult { APPLIED, WINDOW_EXPIRED, NOT_EDITABLE, UNCHANGED }

/** Ids of forwarded copies plus attachments that must be uploaded before the copies can leave the device. */
data class ForwardResult(val messageIds: List<Ulid>, val pendingUploads: List<Ulid>)

/** Rules shared by the repository and the UI (which greys out actions that would be rejected). */
object MessageRules {
    /** Edit window (Phase 101). */
    val EDIT_WINDOW: Duration = Duration.ofHours(48)

    /** Per-chat disappearing timers offered in the UI (Phase 102), in seconds. */
    val DISAPPEARING_TIMERS: List<Long> = listOf(
        30L,
        5 * 60L,
        60 * 60L,
        24 * 60 * 60L,
        7 * 24 * 60 * 60L,
        30 * 24 * 60 * 60L,
        90 * 24 * 60 * 60L,
    )

    fun canEdit(isOutgoing: Boolean, isRevoked: Boolean, sentAt: Instant, now: Instant, hasText: Boolean): Boolean =
        isOutgoing && !isRevoked && hasText && Duration.between(sentAt, now) <= EDIT_WINDOW
}
