package com.aether.feature.chat.model

import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.model.TransferState
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.sync.chat.MessageRules
import com.aether.core.sync.chat.MessageText
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.chat.VCard
import com.aether.core.sync.share.CalendarEvent
import com.aether.core.sync.share.Ics
import com.aether.feature.chat.markdown.MarkdownDocument
import com.aether.feature.chat.markdown.MarkdownParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Pure Room → UI mapping (runs inside the paging transform, never on the main thread). */
class MessageUiMapper(private val selfUserId: String, private val now: () -> Instant) {
    fun map(row: MessageWithRelations): MessageUiModel {
        val m = row.message
        val kind = kindOf(m.type, row)
        val body = MessageText.of(m.type, m.body)?.takeIf { it.isNotEmpty() }
        return MessageUiModel(
            id = m.id.toString(),
            chatId = m.chatId.toString(),
            senderId = m.senderUserId,
            senderName = row.sender?.displayName,
            isOutgoing = m.isOutgoing,
            kind = kind,
            body = body,
            markdown = if (body != null && kind != MessageKind.POLL && kind != MessageKind.CHECKLIST && kind != MessageKind.EVENT) {
                MarkdownParser.parse(body)
            } else {
                MarkdownDocument.EMPTY
            },
            timestampMillis = m.timestamp.toEpochMilli(),
            tick = if (m.isOutgoing) tickOf(m.status) else null,
            isFailed = m.status == MessageStatus.FAILED,
            isEdited = m.editedAt != null,
            isRevoked = m.isRevoked,
            isRevokedByAdmin = m.revokedByAdmin,
            forwardCount = m.forwardCount,
            isStarred = row.isStarred,
            isViewOnce = m.isViewOnce,
            viewOnceConsumed = m.isViewOnce && m.viewedAt != null,
            isSilent = m.isSilent,
            expiresAtMillis = m.expiresAt?.toEpochMilli(),
            replyTo = row.replyTo?.let(::replyOf),
            attachments = row.orderedAttachments.map(::attachmentOf).toImmutableList(),
            reactions = reactionsOf(row),
            poll = pollOf(row),
            checklist = if (m.type == MessageType.CHECKLIST) {
                ChecklistUi(
                    title = body.orEmpty(),
                    items = row.visibleChecklistItems.map {
                        ChecklistItemUi(it.id.toString(), it.text, it.isChecked, it.checkedBy, pending = false)
                    }.toImmutableList(),
                )
            } else {
                null
            },
            location = row.location?.let { LocationUi(it.latitude, it.longitude, it.label, it.address, it.isLive, it.mapThumbnailPath) },
            event = if (kind == MessageKind.EVENT) m.body?.let(Ics::parse)?.let { EventUi(it.title, eventWhen(it), it.location) } else null,
            contact = row.contactCards.firstOrNull()?.let {
                ContactUi(it.displayName, VCard.phoneNumbers(it.vcard).toImmutableList(), it.aetherUserId)
            },
            linkPreview = row.linkPreview?.takeIf { p -> m.body?.contains(p.url) == true }?.let {
                LinkPreviewUi(
                    it.url,
                    it.title,
                    it.description,
                    it.siteName,
                    it.thumbHash?.let { hash -> ThumbHashBytes(hash.toByteArray()) },
                )
            },
            threadReplyCount = m.threadReplyCount,
            canEdit = MessageRules.canEdit(m.isOutgoing, m.isRevoked, m.timestamp, now(), body != null && kind.supportsEdit()),
            timerNotice = if (m.systemEvent == SystemEvent.DISAPPEARING_TIMER) TimerNoticeUi(m.systemValue) else null,
            groupNotice = groupNoticeOf(m),
            securityNotice = when (m.systemEvent) {
                SystemEvent.SECURITY_CODE_CHANGED -> SecurityNoticeUi(SecurityNoticeKind.CHANGED, wasVerified = m.systemValue == 1L)
                SystemEvent.IDENTITY_VERIFIED ->
                    SecurityNoticeUi(if (m.systemValue == 1L) SecurityNoticeKind.VERIFIED else SecurityNoticeKind.UNVERIFIED)
                else -> null
            },
            isPendingNotice = m.systemEvent == SystemEvent.MESSAGE_PENDING,
        )
    }

    private fun groupNoticeOf(m: MessageEntity): GroupNoticeUi? {
        val kind = when (m.systemEvent) {
            SystemEvent.GROUP_CREATED -> GroupNoticeKind.CREATED
            SystemEvent.MEMBERS_ADDED -> GroupNoticeKind.ADDED
            SystemEvent.MEMBERS_REMOVED -> GroupNoticeKind.REMOVED
            SystemEvent.MEMBER_LEFT -> GroupNoticeKind.LEFT
            SystemEvent.ROLE_CHANGED -> GroupNoticeKind.ROLE_CHANGED
            SystemEvent.GROUP_RENAMED -> GroupNoticeKind.RENAMED
            SystemEvent.GROUP_ICON_CHANGED -> GroupNoticeKind.ICON_CHANGED
            SystemEvent.GROUP_DESCRIPTION_CHANGED -> GroupNoticeKind.DESCRIPTION_CHANGED
            SystemEvent.NONE, SystemEvent.DISAPPEARING_TIMER, SystemEvent.SECURITY_CODE_CHANGED, SystemEvent.IDENTITY_VERIFIED,
            SystemEvent.MESSAGE_PENDING,
            -> return null
        }
        val targets = if (kind == GroupNoticeKind.ADDED || kind == GroupNoticeKind.REMOVED || kind == GroupNoticeKind.ROLE_CHANGED) {
            SystemNotices.membersOf(m.systemArgs).map { NoticeTarget(it, isSelf = it == selfUserId, name = it.take(SHORT_ID)) }
        } else {
            emptyList()
        }
        val role = when (m.systemValue?.toInt()) {
            GroupRole.OWNER.code -> NoticeRole.OWNER
            GroupRole.ADMIN.code -> NoticeRole.ADMIN
            GroupRole.MODERATOR.code -> NoticeRole.MODERATOR
            GroupRole.MEMBER.code -> NoticeRole.MEMBER
            else -> null
        }.takeIf { kind == GroupNoticeKind.ROLE_CHANGED }
        return GroupNoticeUi(kind, targets.toImmutableList(), role, m.systemArgs.takeIf { kind == GroupNoticeKind.RENAMED })
    }

    private fun MessageKind.supportsEdit() =
        this != MessageKind.POLL && this != MessageKind.CHECKLIST && this != MessageKind.LOCATION && this != MessageKind.EVENT

    private fun replyOf(target: MessageEntity) = ReplyPreviewUi(
        messageId = target.id.toString(),
        authorId = target.senderUserId,
        isOwn = target.isOutgoing,
        snippet = if (target.isRevoked) "" else MessageText.of(target.type, target.body).orEmpty().take(SNIPPET_CHARS),
        kind = kindOf(target.type, null),
    )

    private fun reactionsOf(row: MessageWithRelations) = row.reactions
        .groupBy { it.emoji }
        .map { (emoji, list) ->
            ReactionPillUi(emoji, list.size, list.any { it.reactorUserId == selfUserId }, list.any { it.isPending })
        }
        .sortedWith(
            compareByDescending<ReactionPillUi> { it.count }
                .thenBy { pill -> row.reactions.filter { it.emoji == pill.emoji }.minOf { it.reactedAt } },
        )
        .toImmutableList()

    private fun pollOf(row: MessageWithRelations): PollUi? {
        val p = row.poll ?: return null
        val tally = p.tally
        val voters = p.voterCount
        val mine = p.choicesOf(selfUserId)
        val totalVotes = tally.values.sum().coerceAtLeast(1)
        return PollUi(
            pollId = p.poll.id.toString(),
            question = p.poll.question,
            options = p.orderedOptions.map { option ->
                val votes = tally[option.optionIndex] ?: 0
                PollOptionUi(
                    index = option.optionIndex,
                    text = option.text,
                    votes = votes,
                    fraction = votes.toFloat() / totalVotes,
                    selectedBySelf = option.optionIndex in mine,
                    isCorrect = p.poll.isQuiz && p.poll.correctOptionIndex == option.optionIndex,
                )
            }.toImmutableList(),
            multipleChoice = p.poll.isMultipleChoice,
            anonymous = p.poll.isAnonymous,
            isQuiz = p.poll.isQuiz,
            explanation = p.poll.explanation,
            totalVoters = voters,
            hasVoted = mine.isNotEmpty(),
            closed = p.poll.closedAt != null,
            isOwn = row.message.isOutgoing,
        )
    }

    private fun attachmentOf(a: AttachmentEntity): AttachmentUi {
        val w = a.width ?: 0
        val h = a.height ?: 0
        val transferring = a.transferState == TransferState.UPLOADING || a.transferState == TransferState.DOWNLOADING
        return AttachmentUi(
            id = a.id.toString(),
            mimeType = a.mimeType,
            fileName = a.fileName,
            sizeBytes = a.sizeBytes,
            aspectRatio = if (w > 0 && h > 0) w.toFloat() / h else 1f,
            durationMs = a.durationMs ?: 0,
            thumbHash = a.thumbHash?.let { ThumbHashBytes(it.toByteArray()) },
            localPath = a.localPath,
            waveform = a.waveform?.toByteArray()?.map { (it.toInt() and 0xFF) / MAX_BYTE }?.toImmutableList() ?: persistentListOf(),
            progress = if (transferring && a.sizeBytes > 0) (a.transferredBytes.toFloat() / a.sizeBytes).coerceIn(0f, 1f) else null,
            isUploaded = a.remoteId != null,
            transcription = a.transcription,
            pageCount = a.pageCount,
            expired = a.localPath == null && a.transferState == TransferState.EXPIRED,
        )
    }

    companion object {
        private const val SNIPPET_CHARS = 120
        private const val SHORT_ID = 8
        private const val MAX_BYTE = 255f

        fun tickOf(status: MessageStatus): MessageTickStatus? = when (status) {
            MessageStatus.QUEUED, MessageStatus.SENDING, MessageStatus.SCHEDULED -> MessageTickStatus.Queued
            MessageStatus.SENT -> MessageTickStatus.Sent
            MessageStatus.DELIVERED -> MessageTickStatus.Delivered
            MessageStatus.READ, MessageStatus.PLAYED -> MessageTickStatus.Read
            MessageStatus.FAILED -> MessageTickStatus.Failed
            MessageStatus.RECEIVED, MessageStatus.UNKNOWN -> null
        }

        fun kindOf(type: MessageType, row: MessageWithRelations?): MessageKind = when (type) {
            MessageType.TEXT, MessageType.STORY_REPLY -> MessageKind.TEXT
            MessageType.IMAGE -> MessageKind.IMAGE
            MessageType.VIDEO -> MessageKind.VIDEO
            MessageType.GIF -> MessageKind.GIF
            MessageType.VOICE_NOTE -> MessageKind.VOICE_NOTE
            MessageType.VIDEO_CIRCLE -> MessageKind.VIDEO_CIRCLE
            MessageType.DOCUMENT -> MessageKind.DOCUMENT
            MessageType.ALBUM -> if ((row?.attachments?.size ?: 2) > 1) MessageKind.ALBUM else MessageKind.IMAGE
            MessageType.STICKER -> MessageKind.STICKER
            MessageType.LOCATION, MessageType.LIVE_LOCATION -> MessageKind.LOCATION
            MessageType.CONTACT_CARD -> MessageKind.CONTACT
            MessageType.POLL -> MessageKind.POLL
            MessageType.CHECKLIST -> MessageKind.CHECKLIST
            MessageType.SYSTEM -> MessageKind.SYSTEM
            MessageType.CALL_EVENT -> MessageKind.CALL_EVENT
            MessageType.CALENDAR_EVENT -> MessageKind.EVENT
            MessageType.UNKNOWN -> MessageKind.UNSUPPORTED
        }
    }
}

/** Compact "Sat, Dec 20 · 6:00 PM" for the invite bubble (device zone; all-day events show the date only). */
internal fun eventWhen(event: CalendarEvent, zone: ZoneId = ZoneId.systemDefault()): String {
    val start = event.start.atZone(if (event.allDay) event.zone else zone)
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(start)
    return if (event.allDay) date else "$date · ${DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(start)}"
}
