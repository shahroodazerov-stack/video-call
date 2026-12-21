package com.aether.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.aether.core.common.id.Ulid
import com.aether.core.database.model.ChatType
import java.time.Instant

/**
 * A conversation (1:1, group, channel, community announcements, or note-to-self) with all per-chat state the
 * Home hub renders: ordering, unread counters, pin/archive/mute/vault flags and per-chat privacy settings.
 *
 * `hlc` is the packed Hybrid Logical Clock (48-bit wall millis | 16-bit counter) of the last multi-device state
 * change (archive, pin, mute, read marker) so `SelfSync` updates converge last-writer-wins (Phase 070/166).
 */
@Entity(
    tableName = "chats",
    foreignKeys = [
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["id"],
            childColumns = ["peer_user_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["peer_user_id"], unique = true),
        Index(value = ["is_archived", "is_locked", "pinned_at", "last_message_at"]),
        Index(value = ["type"]),
    ],
)
data class ChatEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: Ulid,
    @ColumnInfo(name = "type") val type: ChatType,
    /** Counterpart of a [ChatType.DIRECT] chat; `null` for every other type. */
    @ColumnInfo(name = "peer_user_id") val peerUserId: String? = null,
    @ColumnInfo(name = "title") val title: String? = null,
    @ColumnInfo(name = "last_message_id") val lastMessageId: Ulid? = null,
    @ColumnInfo(name = "last_message_at") val lastMessageAt: Instant? = null,
    @ColumnInfo(name = "unread_count") val unreadCount: Int = 0,
    @ColumnInfo(name = "unread_mention_count") val unreadMentionCount: Int = 0,
    @ColumnInfo(name = "is_marked_unread") val isMarkedUnread: Boolean = false,
    @ColumnInfo(name = "last_read_message_id") val lastReadMessageId: Ulid? = null,
    @ColumnInfo(name = "last_read_at") val lastReadAt: Instant? = null,
    /** Non-null when pinned to the top of the chat list; pinned chats sort by this, newest first. */
    @ColumnInfo(name = "pinned_at") val pinnedAt: Instant? = null,
    @ColumnInfo(name = "is_archived") val isArchived: Boolean = false,
    /** Hidden Vault chat: only listed after biometric/PIN unlock (Phase 054). */
    @ColumnInfo(name = "is_locked") val isLocked: Boolean = false,
    /** `null` = not muted; [java.time.Instant.MAX]-like far future = muted "Always". */
    @ColumnInfo(name = "muted_until") val mutedUntil: Instant? = null,
    /** Still notify on @mentions and direct replies while muted (Phase 117). */
    @ColumnInfo(name = "mute_mentions_override") val muteMentionsOverride: Boolean = false,
    /** Disappearing-message timer for new messages; `null` = off. */
    @ColumnInfo(name = "disappearing_timer_seconds") val disappearingTimerSeconds: Long? = null,
    /**
     * HLC of the `DisappearingTimer` operation that set [disappearingTimerSeconds]: the timer is shared by every
     * participant and converges last-writer-wins on this stamp (0 = never set).
     */
    @ColumnInfo(name = "disappearing_timer_hlc", defaultValue = "0") val disappearingTimerHlc: Long = 0,
    /** Per-chat FLAG_SECURE (Phase 055). */
    @ColumnInfo(name = "is_screen_secure") val isScreenSecure: Boolean = false,
    @ColumnInfo(name = "theme_id") val themeId: String? = null,
    @ColumnInfo(name = "wallpaper_id") val wallpaperId: String? = null,
    @ColumnInfo(name = "notification_channel_id") val notificationChannelId: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Instant,
    @ColumnInfo(name = "updated_at") val updatedAt: Instant,
    @ColumnInfo(name = "hlc") val hlc: Long = 0,
    /**
     * A 1:1 chat a non-contact started: kept out of the inbox under "Message requests" until the user accepts it.
     * Until then no read receipts or typing go back, so the sender can't tell the message was seen.
     */
    @ColumnInfo(name = "is_request", defaultValue = "0") val isRequest: Boolean = false,
)
