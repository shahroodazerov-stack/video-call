package com.aether.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.aether.core.common.id.Ulid
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import java.time.Instant

/**
 * One message (decrypted plaintext lives only inside the SQLCipher file).
 *
 * Identity: [id] is the sender-generated ULID used on the wire and by every child table's foreign key.
 * [localId] is an `INTEGER PRIMARY KEY` that aliases SQLite's rowid; it exists so the full-text indexes can be
 * external-content tables keyed by a rowid that `VACUUM` never renumbers (tables without an explicit integer
 * primary key may get new rowids on `VACUUM`, which would silently corrupt FTS mappings).
 *
 * Paging: the `(chat_id, timestamp DESC, local_id DESC)` index serves the conversation `PagingSource`
 * (newest first, deterministic tie-break) as a pure index range scan.
 */
@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chat_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["id"], unique = true),
        Index(
            value = ["chat_id", "timestamp", "local_id"],
            orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC],
            name = "index_messages_chat_timeline",
        ),
        Index(value = ["chat_id", "thread_root_id", "timestamp"]),
        Index(value = ["chat_id", "type", "timestamp"]),
        Index(value = ["reply_to_message_id"]),
        Index(value = ["expires_at"]),
        Index(value = ["scheduled_at"]),
        Index(value = ["broadcast_id"]),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "local_id") val localId: Long = 0,
    @ColumnInfo(name = "id") val id: Ulid,
    @ColumnInfo(name = "chat_id") val chatId: Ulid,
    /** `null` for local system events (e.g. "Security code changed"). */
    @ColumnInfo(name = "sender_user_id") val senderUserId: String? = null,
    @ColumnInfo(name = "sender_device_id") val senderDeviceId: Int? = null,
    @ColumnInfo(name = "is_outgoing") val isOutgoing: Boolean,
    @ColumnInfo(name = "type") val type: MessageType,
    /** Text or caption. `null` for media without caption and for revoked tombstones. Indexed by FTS. */
    @ColumnInfo(name = "body") val body: String? = null,
    @ColumnInfo(name = "status") val status: MessageStatus,
    /** Sender clock time; the timeline ordering key. */
    @ColumnInfo(name = "timestamp") val timestamp: Instant,
    @ColumnInfo(name = "server_timestamp") val serverTimestamp: Instant? = null,
    @ColumnInfo(name = "received_at") val receivedAt: Instant? = null,
    @ColumnInfo(name = "reply_to_message_id") val replyToMessageId: Ulid? = null,
    /** Root of the thread this message belongs to (Phase 106); `null` for main-timeline messages. */
    @ColumnInfo(name = "thread_root_id") val threadRootId: Ulid? = null,
    @ColumnInfo(name = "thread_reply_count") val threadReplyCount: Int = 0,
    @ColumnInfo(name = "last_thread_reply_at") val lastThreadReplyAt: Instant? = null,
    /** 0 = original; n = forwarded n times ("Forwarded many times" at ≥ 5). */
    @ColumnInfo(name = "forward_count") val forwardCount: Int = 0,
    @ColumnInfo(name = "edited_at") val editedAt: Instant? = null,
    @ColumnInfo(name = "edit_version") val editVersion: Int = 0,
    /** Delete-for-everyone tombstone (Phase 102): body and media are purged, the row stays for ordering. */
    @ColumnInfo(name = "is_revoked") val isRevoked: Boolean = false,
    @ColumnInfo(name = "revoked_at") val revokedAt: Instant? = null,
    /** A group admin deleted it, not its author. */
    @ColumnInfo(name = "revoked_by_admin", defaultValue = "0") val revokedByAdmin: Boolean = false,
    @ColumnInfo(name = "expire_timer_seconds") val expireTimerSeconds: Long? = null,
    /** Set when the disappearing timer starts; `ExpirationSweepWorker` purges rows past this instant. */
    @ColumnInfo(name = "expires_at") val expiresAt: Instant? = null,
    @ColumnInfo(name = "is_view_once") val isViewOnce: Boolean = false,
    @ColumnInfo(name = "viewed_at") val viewedAt: Instant? = null,
    /** Delivered without sound/vibration on the recipient (Phase 104). */
    @ColumnInfo(name = "is_silent") val isSilent: Boolean = false,
    /** Local scheduled-send time; non-null while the message sits in the Scheduled tray. */
    @ColumnInfo(name = "scheduled_at") val scheduledAt: Instant? = null,
    @ColumnInfo(name = "mentions_everyone") val mentionsEveryone: Boolean = false,
    /** Broadcast channel post view counter (Phase 114). */
    @ColumnInfo(name = "view_count") val viewCount: Int = 0,
    /** Packed HLC of the last edit/revoke applied, for LWW convergence across devices. */
    @ColumnInfo(name = "hlc") val hlc: Long = 0,
    /** What a [com.aether.core.database.model.MessageType.SYSTEM] row records; rendered locally, never sent. */
    @ColumnInfo(name = "system_event", defaultValue = "0") val systemEvent: SystemEvent = SystemEvent.NONE,
    /** The event's value: the new timer in seconds for [SystemEvent.DISAPPEARING_TIMER] (`null` = turned off). */
    @ColumnInfo(name = "system_value") val systemValue: Long? = null,
    /** The event's text argument: member user ids (comma-separated) or a new group name; see [SystemEvent]. */
    @ColumnInfo(name = "system_args") val systemArgs: String? = null,
    /** The message in a broadcast list this 1:1 message is a copy of. */
    @ColumnInfo(name = "broadcast_id") val broadcastId: Ulid? = null,
)
