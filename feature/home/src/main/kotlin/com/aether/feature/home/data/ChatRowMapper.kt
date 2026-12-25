package com.aether.feature.home.data

import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.relation.ChatListItem
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.sync.chat.ChatActivity
import com.aether.core.sync.chat.MessageText
import com.aether.core.sync.chat.SystemNotices
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.LiveActivity
import com.aether.feature.home.model.NoticeKind
import com.aether.feature.home.model.PreviewKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** One participant's live activity in a chat, as resolved for its row. */
data class PeerActivity(val userId: String, val activity: ChatActivity)

/**
 * Pure mapping from Room rows (plus ephemeral activity and the names of group senders) to Home rows. Time labels
 * follow the platform convention: time of day today, weekday within the last week, short date before that.
 */
class ChatRowMapper(private val zone: ZoneId, private val locale: Locale) {
    private val timeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
    private val dateFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale)

    fun map(
        item: ChatListItem,
        now: Instant,
        activity: PeerActivity?,
        names: Map<String, UserEntity>,
        selfId: String?,
    ): ChatRowUi {
        val chat = item.chat
        val kind = when (chat.type) {
            ChatType.GROUP, ChatType.COMMUNITY_ANNOUNCEMENTS -> ChatKind.Group
            ChatType.CHANNEL -> ChatKind.Channel
            ChatType.NOTE_TO_SELF -> ChatKind.NoteToSelf
            ChatType.BROADCAST -> ChatKind.Group
            ChatType.DIRECT, ChatType.UNKNOWN -> ChatKind.Direct
        }
        val title = chat.title?.takeIf { it.isNotBlank() }
            ?: item.group?.name
            ?: item.channel?.name
            ?: item.peer?.displayName?.takeIf { it.isNotBlank() }
            ?: item.peer?.username?.let { "@$it" }
            ?: ""
        val avatar = AvatarUiModel(
            id = chat.peerUserId ?: chat.id.toString(),
            displayName = title.ifBlank { "?" },
            imageUrl = item.peer?.avatarLocalPath?.let { "file://$it" },
        )
        val last = item.lastMessage
        val preview = when {
            last == null -> ChatPreview.Empty
            last.isRevoked -> ChatPreview.Deleted
            last.systemEvent != SystemEvent.NONE -> ChatPreview.Notice(
                kind = noticeKind(last, selfId),
                fromSelf = last.isOutgoing,
                sender = if (kind == ChatKind.Group && !last.isOutgoing) last.senderUserId?.let { names[it]?.displayName } else null,
            )
            else -> ChatPreview.Message(
                kind = previewKind(last.type),
                text = MessageText.of(last.type, last.body)?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(MAX_PREVIEW),
                fromSelf = last.isOutgoing,
                sender = when {
                    last.isOutgoing -> null
                    kind == ChatKind.Group -> last.senderUserId?.let { names[it]?.displayName }
                    else -> null
                },
            )
        }
        val live = activity?.takeIf { it.userId != selfId }?.let {
            val liveKind = when (it.activity) {
                ChatActivity.TYPING -> ActivityKind.Typing
                ChatActivity.RECORDING_VOICE -> ActivityKind.RecordingVoice
                ChatActivity.RECORDING_VIDEO -> ActivityKind.RecordingVideo
                ChatActivity.IDLE -> null
            }
            liveKind?.let { k -> LiveActivity(k, actor = if (kind == ChatKind.Group) names[it.userId]?.displayName else null) }
        }
        return ChatRowUi(
            id = chat.id.toString(),
            title = title,
            avatar = avatar,
            kind = kind,
            preview = preview,
            timeLabel = (chat.lastMessageAt ?: chat.createdAt).let { timeLabel(it, now) },
            unread = chat.unreadCount,
            mentions = chat.unreadMentionCount,
            markedUnread = chat.isMarkedUnread,
            muted = chat.mutedUntil?.isAfter(now) == true,
            pinned = chat.pinnedAt != null,
            draft = item.draft?.text?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_PREVIEW),
            activity = live,
            tick = last?.takeIf { it.isOutgoing && !it.isRevoked && it.type != MessageType.SYSTEM }?.status?.let(::tick),
            archived = chat.isArchived,
        )
    }

    fun timeLabel(at: Instant, now: Instant): String {
        val day = at.atZone(zone).toLocalDate()
        val today = now.atZone(zone).toLocalDate()
        val age = ChronoUnit.DAYS.between(day, today)
        return when {
            age <= 0L -> timeFormat.format(at.atZone(zone))
            age < WEEK -> day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            else -> dateFormat.format(day)
        }
    }

    companion object {
        private const val MAX_PREVIEW = 160
        private const val WEEK = 7L

        /** Senders whose names a set of rows needs (group chats' last messages and activity). */
        fun nameIds(items: List<ChatListItem>, activity: Map<String, PeerActivity>): Set<String> =
            items.filter { it.chat.type == ChatType.GROUP || it.chat.type == ChatType.COMMUNITY_ANNOUNCEMENTS }
                .flatMap { listOfNotNull(it.lastMessage?.senderUserId, activity[it.chat.id.toString()]?.userId) }
                .toSet()

        /** The presence scope of a row (`PresenceRepository` convention): peer id for 1:1, group id for groups. */
        fun scopeKey(item: ChatListItem): String =
            item.chat.peerUserId ?: item.group?.id?.toString() ?: item.chat.id.toString()

        /** The activity shown on a row: someone other than [selfId], deterministic when several are active. */
        fun activityOf(item: ChatListItem, all: Map<String, Map<String, ChatActivity>>, selfId: String?): PeerActivity? =
            all[scopeKey(item)].orEmpty().entries
                .filter { it.key != selfId && it.value != ChatActivity.IDLE }
                .minByOrNull { it.key }
                ?.let { PeerActivity(it.key, it.value) }

        fun noticeKind(last: MessageEntity, selfId: String?): NoticeKind = when (last.systemEvent) {
            SystemEvent.NONE, SystemEvent.DISAPPEARING_TIMER -> if (last.systemValue != null) NoticeKind.TimerOn else NoticeKind.TimerOff
            SystemEvent.GROUP_CREATED -> NoticeKind.Created
            SystemEvent.MEMBERS_ADDED ->
                if (selfId != null && selfId in SystemNotices.membersOf(last.systemArgs)) NoticeKind.AddedYou else NoticeKind.Added
            SystemEvent.MEMBERS_REMOVED -> NoticeKind.Removed
            SystemEvent.MEMBER_LEFT -> NoticeKind.Left
            SystemEvent.ROLE_CHANGED -> NoticeKind.RoleChanged
            SystemEvent.GROUP_RENAMED -> NoticeKind.Renamed
            SystemEvent.GROUP_ICON_CHANGED -> NoticeKind.IconChanged
            SystemEvent.GROUP_DESCRIPTION_CHANGED -> NoticeKind.DescriptionChanged
            SystemEvent.SECURITY_CODE_CHANGED -> NoticeKind.SafetyNumberChanged
            SystemEvent.IDENTITY_VERIFIED -> if (last.systemValue == 1L) NoticeKind.MarkedVerified else NoticeKind.MarkedUnverified
            SystemEvent.MESSAGE_PENDING -> NoticeKind.MessagePending
        }

        fun previewKind(type: MessageType): PreviewKind = when (type) {
            MessageType.TEXT -> PreviewKind.Text
            MessageType.IMAGE -> PreviewKind.Photo
            MessageType.VIDEO -> PreviewKind.Video
            MessageType.VOICE_NOTE -> PreviewKind.Voice
            MessageType.VIDEO_CIRCLE -> PreviewKind.VideoCircle
            MessageType.DOCUMENT -> PreviewKind.Document
            MessageType.STICKER -> PreviewKind.Sticker
            MessageType.GIF -> PreviewKind.Gif
            MessageType.LOCATION, MessageType.LIVE_LOCATION -> PreviewKind.Location
            MessageType.CONTACT_CARD -> PreviewKind.Contact
            MessageType.POLL -> PreviewKind.Poll
            MessageType.CHECKLIST -> PreviewKind.Checklist
            MessageType.CALL_EVENT -> PreviewKind.Call
            MessageType.ALBUM -> PreviewKind.Album
            MessageType.CALENDAR_EVENT -> PreviewKind.Event
            MessageType.STORY_REPLY -> PreviewKind.StoryReply
            MessageType.SYSTEM, MessageType.UNKNOWN -> PreviewKind.Other
        }

        fun tick(status: MessageStatus): MessageTickStatus? = when (status) {
            MessageStatus.QUEUED, MessageStatus.SENDING, MessageStatus.SCHEDULED -> MessageTickStatus.Queued
            MessageStatus.SENT -> MessageTickStatus.Sent
            MessageStatus.DELIVERED -> MessageTickStatus.Delivered
            MessageStatus.READ, MessageStatus.PLAYED -> MessageTickStatus.Read
            MessageStatus.FAILED -> MessageTickStatus.Failed
            MessageStatus.RECEIVED, MessageStatus.UNKNOWN -> null
        }
    }
}
