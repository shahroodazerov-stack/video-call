package com.aether.core.database.dao

import androidx.paging.PagingSource
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageEditEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.relation.MessageBundle
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.database.relation.PurgeResult
import com.aether.core.database.relation.ThreadParticipant
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * Messages and their content rows. Reads are reactive (`Flow` / `PagingSource`) and load relations with
 * `@Transaction` + `@Relation` (one query per relation per page, never per row). Multi-row writes are
 * `@Transaction` helpers so a message, its children, the chat summary and the outbox entry change atomically.
 */
@Dao
abstract class MessageDao {
    // region Basic reads

    @Query("SELECT * FROM messages WHERE id = :id")
    abstract suspend fun get(id: Ulid): MessageEntity?

    /**
     * History transfer (Phase 165): delivered, durable messages since [since] outside the Vault, in insertion order
     * after [afterLocalId]. View-once, revoked, disappearing and still-scheduled messages never leave the device.
     */
    @Query(
        """
        SELECT m.* FROM messages m JOIN chats c ON c.id = m.chat_id
        WHERE c.is_locked = 0 AND m.timestamp >= :since AND m.local_id > :afterLocalId
          AND m.is_view_once = 0 AND m.is_revoked = 0 AND m.expires_at IS NULL AND m.expire_timer_seconds IS NULL
          AND m.scheduled_at IS NULL
        ORDER BY m.local_id LIMIT :limit
        """,
    )
    abstract suspend fun transferable(since: Instant, afterLocalId: Long, limit: Int): List<MessageEntity>

    @Query("SELECT local_id FROM messages WHERE id = :id")
    abstract suspend fun localIdOf(id: Ulid): Long?

    @Transaction
    @Query("SELECT * FROM messages WHERE id = :id")
    abstract suspend fun getWithRelations(id: Ulid): MessageWithRelations?

    @Transaction
    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    abstract suspend fun getWithRelations(ids: List<Ulid>): List<MessageWithRelations>

    @Transaction
    @Query("SELECT * FROM messages WHERE id = :id")
    abstract fun observe(id: Ulid): Flow<MessageWithRelations?>

    @Query("SELECT COUNT(*) FROM messages WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL")
    abstract fun observeCount(chatId: Ulid): Flow<Int>

    // endregion
    // region Paging

    /** Main conversation timeline, newest first (`reverseLayout = true`), served by `index_messages_chat_timeline`. */
    @Transaction
    @Query(
        """
        SELECT * FROM messages
        WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL
        ORDER BY timestamp DESC, local_id DESC
        """,
    )
    abstract fun pagingSource(chatId: Ulid): PagingSource<Int, MessageWithRelations>

    /**
     * One page of a chat for export (Phase 118), oldest first, keyset-paginated on (timestamp, local_id) so no single query
     * materialises a large chat. Thread replies are included; scheduled (unsent) messages are not.
     */
    @Transaction
    @Query(
        """
        SELECT * FROM messages
        WHERE chat_id = :chatId AND scheduled_at IS NULL
            AND (timestamp > :after OR (timestamp = :after AND local_id > :afterLocalId))
        ORDER BY timestamp ASC, local_id ASC LIMIT :limit
        """,
    )
    abstract suspend fun exportPage(chatId: Ulid, after: Instant, afterLocalId: Long, limit: Int): List<MessageWithRelations>

    /** Replies of one thread, newest first. */
    @Transaction
    @Query(
        """
        SELECT * FROM messages
        WHERE chat_id = :chatId AND thread_root_id = :rootId AND scheduled_at IS NULL
        ORDER BY timestamp DESC, local_id DESC
        """,
    )
    abstract fun threadPagingSource(chatId: Ulid, rootId: Ulid): PagingSource<Int, MessageWithRelations>

    /** Who replied in each thread of a chat (Phase 106), most recent repliers first, for the avatars on parent bubbles. */
    @Query(
        """
        SELECT thread_root_id AS root_id, sender_user_id AS user_id, MAX(timestamp) AS last_reply_at FROM messages
        WHERE chat_id = :chatId AND thread_root_id IS NOT NULL AND sender_user_id IS NOT NULL AND scheduled_at IS NULL
        GROUP BY thread_root_id, sender_user_id
        ORDER BY last_reply_at DESC
        """,
    )
    abstract fun observeThreadParticipants(chatId: Ulid): Flow<List<ThreadParticipant>>

    /** Shared-media / docs / links / voice-notes tabs of the contact info drawer. */
    @Transaction
    @Query(
        """
        SELECT * FROM messages
        WHERE chat_id = :chatId AND type IN (:types) AND is_revoked = 0 AND scheduled_at IS NULL
        ORDER BY timestamp DESC, local_id DESC
        """,
    )
    abstract fun mediaPagingSource(chatId: Ulid, types: List<MessageType>): PagingSource<Int, MessageWithRelations>

    /** Last [limit] timeline messages (Quick-Peek preview, notifications). */
    @Transaction
    @Query(
        """
        SELECT * FROM messages
        WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL
        ORDER BY timestamp DESC, local_id DESC LIMIT :limit
        """,
    )
    abstract fun observeLatest(chatId: Ulid, limit: Int): Flow<List<MessageWithRelations>>

    /**
     * Zero-based index of [messageId] in [pagingSource] order, used as the initial paging key for
     * scroll-to-replied-message and jump-to-mention.
     */
    @Query(
        """
        SELECT COUNT(*) FROM messages n, messages t
        WHERE t.id = :messageId AND n.chat_id = t.chat_id AND n.thread_root_id IS NULL AND n.scheduled_at IS NULL
          AND (n.timestamp > t.timestamp OR (n.timestamp = t.timestamp AND n.local_id > t.local_id))
        """,
    )
    abstract suspend fun timelinePositionOf(messageId: Ulid): Int

    /** Number of timeline messages newer than [after]: the position of the unread divider. */
    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL AND timestamp > :after
        """,
    )
    abstract suspend fun countNewerThan(chatId: Ulid, after: Instant): Int

    /** The chat's newest timeline notice recording [event] (`SYSTEM` rows only), or `null`. */
    @Query(
        """
        SELECT * FROM messages WHERE chat_id = :chatId AND type = 15 AND system_event = :event
        ORDER BY timestamp DESC, id DESC LIMIT 1
        """,
    )
    abstract suspend fun latestNotice(chatId: Ulid, event: SystemEvent): MessageEntity?

    @Query(
        """
        SELECT m.* FROM messages m JOIN mentions x ON x.message_id = m.id
        WHERE m.chat_id = :chatId AND x.user_id = :userId AND m.timestamp > :after AND m.is_revoked = 0
        ORDER BY m.timestamp ASC, m.local_id ASC
        """,
    )
    abstract fun observeMentionsSince(chatId: Ulid, userId: String, after: Instant): Flow<List<MessageEntity>>

    // endregion
    // region Writes

    /** Inserts unless a message with the same ULID exists; returns the new `local_id` or -1 for a duplicate. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insert(message: MessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertAll(messages: List<MessageEntity>): List<Long>

    /** Updates by `local_id`; prefer the targeted helpers below for partial changes. */
    @Update
    abstract suspend fun update(message: MessageEntity): Int

    /** Inserts or fully replaces the row with the same ULID, keeping its `local_id` (and thus its FTS mapping). */
    @Transaction
    open suspend fun upsert(message: MessageEntity) {
        val existing = localIdOf(message.id)
        if (existing == null) insert(message.copy(localId = 0)) else update(message.copy(localId = existing))
    }

    @Query("UPDATE messages SET status = :status WHERE id = :id")
    abstract suspend fun setStatus(id: Ulid, status: MessageStatus): Int

    /**
     * Moves an outgoing message forward along QUEUED → SENDING → SENT → DELIVERED → READ → PLAYED and never backwards,
     * so receipts arriving out of order cannot regress the ticks. Returns 1 if the status changed.
     */
    open suspend fun advanceDeliveryStatus(id: Ulid, status: MessageStatus): Int {
        require(status.code in MessageStatus.SENDING.code..MessageStatus.PLAYED.code) { "not a delivery progression status" }
        return advanceStatusRaw(id, status).also { if (it > 0) advanceBroadcastOf(id) }
    }

    /** A message in a broadcast list has got as far as the slowest of its copies (those that failed do not count). */
    @Query(
        """
        UPDATE messages SET status = MAX(status, (
            SELECT MIN(copy.status) FROM messages copy WHERE copy.broadcast_id = messages.id AND copy.status BETWEEN 1 AND 6
        ))
        WHERE id = (SELECT broadcast_id FROM messages WHERE id = :copy) AND status BETWEEN 1 AND 6
        """,
    )
    protected abstract suspend fun advanceBroadcastOf(copy: Ulid)

    /** The 1:1 copies made of [id], a message in a broadcast list. */
    @Query("SELECT * FROM messages WHERE broadcast_id = :id")
    abstract suspend fun broadcastCopies(id: Ulid): List<MessageEntity>

    @Query("UPDATE messages SET status = :status WHERE id = :id AND status BETWEEN 1 AND 6 AND status < :status")
    protected abstract suspend fun advanceStatusRaw(id: Ulid, status: MessageStatus): Int

    /** The stored incoming messages among [ids], with what a receipt for them needs. */
    @Query("SELECT id, chat_id, sender_user_id FROM messages WHERE id IN (:ids) AND is_outgoing = 0")
    abstract suspend fun receivedAmong(ids: List<Ulid>): List<ReceivedMessageRef>

    /**
     * Own messages of [chatId] in id (time) order from [from] on. The unary `+` keeps SQLite on the id index, so only
     * messages from [from] on are read rather than the chat's whole history read and sorted.
     */
    @Query(
        """
        SELECT id FROM messages WHERE +chat_id = :chatId AND is_outgoing = 1 AND type != :notice AND id >= :from
        ORDER BY id LIMIT :limit
        """,
    )
    protected abstract suspend fun sentFromExcept(chatId: Ulid, notice: MessageType, from: Ulid, limit: Int): List<Ulid>

    open suspend fun sentFrom(chatId: Ulid, from: Ulid, limit: Int): List<Ulid> =
        sentFromExcept(chatId, MessageType.SYSTEM, from, limit)

    /**
     * The [count] incoming messages of [chatId] that arrived last (its unread ones, given its unread count). The unary
     * `+` makes SQLite walk back from the newest arrival and stop at [count], instead of sorting the whole chat.
     */
    @Query(
        """
        SELECT id, chat_id, sender_user_id FROM messages
        WHERE +chat_id = :chatId AND is_outgoing = 0 AND type != :notice ORDER BY local_id DESC LIMIT :count
        """,
    )
    protected abstract suspend fun lastReceivedExcept(chatId: Ulid, notice: MessageType, count: Int): List<ReceivedMessageRef>

    open suspend fun lastReceived(chatId: Ulid, count: Int): List<ReceivedMessageRef> =
        lastReceivedExcept(chatId, MessageType.SYSTEM, count)

    @Query("UPDATE messages SET server_timestamp = :serverTimestamp WHERE id = :id")
    abstract suspend fun setServerTimestamp(id: Ulid, serverTimestamp: Instant): Int

    @Query("UPDATE messages SET view_count = MAX(view_count, :count) WHERE id = :id")
    abstract suspend fun updateViewCount(id: Ulid, count: Int): Int

    // endregion
    // region Bundles (message + children + chat summary + outbox)

    @Upsert
    abstract suspend fun upsertAttachments(attachments: List<AttachmentEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertMentions(mentions: List<MentionEntity>)

    @Upsert
    abstract suspend fun upsertLinkPreview(preview: LinkPreviewEntity)

    @Upsert
    abstract suspend fun upsertLocation(location: MessageLocationEntity)

    @Upsert
    abstract suspend fun upsertContactCards(cards: List<ContactCardEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertOutbox(entry: OutboxEntity)

    /** Writes a message with all child rows. Returns `false` (writing nothing) if the ULID already exists. */
    @Transaction
    open suspend fun insertBundle(bundle: MessageBundle): Boolean {
        if (insert(bundle.message.copy(localId = 0)) == -1L) return false
        if (bundle.attachments.isNotEmpty()) upsertAttachments(bundle.attachments)
        if (bundle.mentions.isNotEmpty()) insertMentions(bundle.mentions)
        bundle.linkPreview?.let { upsertLinkPreview(it) }
        bundle.location?.let { upsertLocation(it) }
        if (bundle.contactCards.isNotEmpty()) upsertContactCards(bundle.contactCards)
        return true
    }

    /**
     * Stores a received message: content rows, thread counters or chat summary, and unread counters, atomically.
     * Duplicate deliveries (same ULID) are ignored and return `false`.
     */
    @Transaction
    open suspend fun insertIncoming(bundle: MessageBundle, countAsUnread: Boolean, mentionsSelf: Boolean): Boolean {
        if (!insertBundle(bundle)) return false
        val message = bundle.message
        val root = message.threadRootId
        if (root != null) {
            bumpThread(root, message.timestamp)
        } else {
            updateChatSummary(message.chatId, message.id, message.timestamp)
            if (countAsUnread) incrementUnread(message.chatId, if (mentionsSelf) 1 else 0)
        }
        return true
    }

    /**
     * Stores an outgoing message and its outbox entry in one transaction (offline-first send: the UI shows the
     * queued bubble from this write; the outbox processor delivers it later). Scheduled messages do not touch the
     * chat summary until released.
     */
    @Transaction
    open suspend fun insertOutgoing(bundle: MessageBundle, outbox: OutboxEntity): Boolean {
        require(bundle.message.isOutgoing) { "insertOutgoing requires an outgoing message" }
        if (!insertBundle(bundle)) return false
        insertOutbox(outbox)
        val message = bundle.message
        val root = message.threadRootId
        when {
            message.scheduledAt != null -> Unit
            root != null -> bumpThread(root, message.timestamp)
            else -> updateChatSummary(message.chatId, message.id, message.timestamp)
        }
        return true
    }

    @Query(
        """
        UPDATE chats SET last_message_id = :messageId, last_message_at = :at, updated_at = :at
        WHERE id = :chatId AND (last_message_at IS NULL OR last_message_at <= :at)
        """,
    )
    abstract suspend fun updateChatSummary(chatId: Ulid, messageId: Ulid, at: Instant): Int

    @Query("UPDATE chats SET unread_count = unread_count + 1, unread_mention_count = unread_mention_count + :mentions WHERE id = :chatId")
    protected abstract suspend fun incrementUnread(chatId: Ulid, mentions: Int)

    @Query(
        """
        UPDATE messages SET thread_reply_count = thread_reply_count + 1,
            last_thread_reply_at = MAX(COALESCE(last_thread_reply_at, 0), :at)
        WHERE id = :rootId
        """,
    )
    protected abstract suspend fun bumpThread(rootId: Ulid, at: Instant)

    // endregion
    // region Scheduled & silent sends

    @Transaction
    /**
     * When the local user last posted (or is scheduled to post) in [chatId], ignoring failed sends: the reference point of
     * a group's Slow Mode (Phase 111).
     */
    @Query(
        """
        SELECT MAX(COALESCE(scheduled_at, timestamp)) FROM messages
        WHERE chat_id = :chatId AND is_outgoing = 1 AND status != :failed AND thread_root_id IS NULL
        """,
    )
    protected abstract suspend fun lastOutgoingAtExcept(chatId: Ulid, failed: MessageStatus): Instant?

    open suspend fun lastOutgoingAt(chatId: Ulid): Instant? = lastOutgoingAtExcept(chatId, MessageStatus.FAILED)

    /** Scheduled messages are few: they are found through `scheduled_at`, not by reading the chat's history. */
    @Query("SELECT * FROM messages WHERE +chat_id = :chatId AND scheduled_at > 0 ORDER BY scheduled_at ASC")
    abstract fun observeScheduled(chatId: Ulid): Flow<List<MessageWithRelations>>

    @Query("SELECT * FROM messages WHERE scheduled_at IS NOT NULL AND scheduled_at <= :now ORDER BY scheduled_at ASC")
    abstract suspend fun dueScheduled(now: Instant): List<MessageEntity>

    @Query("SELECT MIN(scheduled_at) FROM messages WHERE scheduled_at IS NOT NULL")
    abstract suspend fun nextScheduledAt(): Instant?

    @Query("UPDATE messages SET scheduled_at = NULL, status = :status, timestamp = :sentAt WHERE id = :id AND scheduled_at IS NOT NULL")
    protected abstract suspend fun clearSchedule(id: Ulid, sentAt: Instant, status: MessageStatus): Int

    /** Moves a due scheduled message into the timeline (now-stamped) and updates the chat summary. */
    @Transaction
    open suspend fun releaseScheduled(id: Ulid, sentAt: Instant): Boolean {
        val message = get(id) ?: return false
        if (clearSchedule(id, sentAt, MessageStatus.QUEUED) == 0) return false
        val root = message.threadRootId
        if (root != null) bumpThread(root, sentAt) else updateChatSummary(message.chatId, id, sentAt)
        return true
    }

    // endregion
    // region Edits (Phase 101)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertEdit(edit: MessageEditEntity)

    @Query("UPDATE messages SET body = :body, edited_at = :editedAt, edit_version = :version, hlc = :hlc WHERE id = :id")
    protected abstract suspend fun writeEdit(id: Ulid, body: String?, editedAt: Instant, version: Int, hlc: Long)

    /**
     * Applies an edit if it is newer (by HLC) than the last applied change; the superseded body goes to the local
     * edit history. Returns `false` for stale, duplicate or post-revoke edits.
     */
    @Transaction
    open suspend fun applyEdit(id: Ulid, newBody: String, editedAt: Instant, hlc: Long): Boolean {
        val current = get(id) ?: return false
        if (current.isRevoked || hlc <= current.hlc) return false
        val version = current.editVersion + 1
        insertEdit(MessageEditEntity(messageId = id, version = version, previousBody = current.body, editedAt = editedAt, hlc = hlc))
        writeEdit(id, newBody, editedAt, version, hlc)
        return true
    }

    @Query("SELECT * FROM message_edits WHERE message_id = :id ORDER BY version DESC")
    abstract fun observeEditHistory(id: Ulid): Flow<List<MessageEditEntity>>

    // endregion
    // region Revoke, view-once, disappearing, delete-for-me (Phases 102/103)

    @Query("SELECT * FROM attachments WHERE message_id IN (:ids)")
    protected abstract suspend fun attachmentsOf(ids: List<Ulid>): List<AttachmentEntity>

    @Query("DELETE FROM attachments WHERE message_id = :id")
    protected abstract suspend fun deleteAttachments(id: Ulid)

    @Query("DELETE FROM mentions WHERE message_id = :id")
    protected abstract suspend fun deleteMentions(id: Ulid)

    @Query("DELETE FROM link_previews WHERE message_id = :id")
    protected abstract suspend fun deleteLinkPreview(id: Ulid)

    @Query("DELETE FROM message_locations WHERE message_id = :id")
    protected abstract suspend fun deleteLocation(id: Ulid)

    @Query("DELETE FROM contact_cards WHERE message_id = :id")
    protected abstract suspend fun deleteContactCards(id: Ulid)

    @Query("DELETE FROM polls WHERE message_id = :id")
    protected abstract suspend fun deletePoll(id: Ulid)

    @Query("DELETE FROM checklist_items WHERE message_id = :id")
    protected abstract suspend fun deleteChecklist(id: Ulid)

    @Query("DELETE FROM message_edits WHERE message_id = :id")
    protected abstract suspend fun deleteEdits(id: Ulid)

    @Query("DELETE FROM reactions WHERE message_id = :id")
    protected abstract suspend fun deleteReactions(id: Ulid)

    @Query("DELETE FROM starred_messages WHERE message_id = :id")
    protected abstract suspend fun deleteStar(id: Ulid)

    @Query("DELETE FROM message_reminders WHERE message_id = :id")
    protected abstract suspend fun deleteReminders(id: Ulid)

    @Query("DELETE FROM pinned_messages WHERE message_id = :id")
    protected abstract suspend fun deletePins(id: Ulid)

    @Query(
        """
        UPDATE messages SET body = NULL, is_revoked = 1, revoked_at = :at, revoked_by_admin = :byAdmin, hlc = MAX(hlc, :hlc)
        WHERE id = :id
        """,
    )
    protected abstract suspend fun markRevoked(id: Ulid, at: Instant, hlc: Long, byAdmin: Boolean)

    /**
     * Delete-for-everyone: the row becomes a content-free tombstone (kept for ordering and the "message deleted"
     * bubble) and every child row is purged. Revocation is terminal, so it wins over any concurrent edit.
     */
    @Transaction
    open suspend fun revoke(id: Ulid, at: Instant, hlc: Long, byAdmin: Boolean = false): PurgeResult {
        val current = get(id) ?: return PurgeResult.EMPTY
        if (current.isRevoked) return PurgeResult.EMPTY
        val attachments = attachmentsOf(listOf(id))
        deleteAttachments(id)
        deleteMentions(id)
        deleteLinkPreview(id)
        deleteLocation(id)
        deleteContactCards(id)
        deletePoll(id)
        deleteChecklist(id)
        deleteEdits(id)
        deleteReactions(id)
        deleteStar(id)
        deleteReminders(id)
        deletePins(id)
        markRevoked(id, at, hlc, byAdmin)
        return PurgeResult.of(0, attachments)
    }

    @Query("UPDATE messages SET viewed_at = :at, body = NULL WHERE id = :id AND is_view_once = 1 AND viewed_at IS NULL")
    protected abstract suspend fun markViewOnceViewed(id: Ulid, at: Instant): Int

    /** Closes a view-once message: text and media rows are wiped immediately; returns files to shred. */
    @Transaction
    open suspend fun consumeViewOnce(id: Ulid, at: Instant): PurgeResult {
        if (markViewOnceViewed(id, at) == 0) return PurgeResult.EMPTY
        val attachments = attachmentsOf(listOf(id))
        deleteAttachments(id)
        return PurgeResult.of(0, attachments)
    }

    /**
     * Starts disappearing timers for messages up to [upTo] that carry a timer but have not started it yet
     * (timers start when the message is read).
     */
    @Query(
        """
        UPDATE messages SET expires_at = :now + expire_timer_seconds * 1000
        WHERE chat_id = :chatId AND expire_timer_seconds IS NOT NULL AND expires_at IS NULL AND timestamp <= :upTo
        """,
    )
    abstract suspend fun startDisappearingTimers(chatId: Ulid, upTo: Instant, now: Instant): Int

    @Query("SELECT MIN(expires_at) FROM messages WHERE expires_at IS NOT NULL")
    abstract suspend fun nextExpiry(): Instant?

    @Query("SELECT a.* FROM attachments a JOIN messages m ON m.id = a.message_id WHERE m.expires_at IS NOT NULL AND m.expires_at <= :now")
    protected abstract suspend fun expiredAttachments(now: Instant): List<AttachmentEntity>

    @Query("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= :now")
    protected abstract suspend fun deleteExpired(now: Instant): Int

    /** Disappearing-message sweep (`ExpirationSweepWorker`): rows are hard-deleted, children cascade. */
    @Transaction
    open suspend fun purgeExpired(now: Instant): PurgeResult {
        val attachments = expiredAttachments(now)
        val doomed = expiredIds(now)
        val chats = forgetUnread(doomed.map { it.id })
        val deleted = deleteExpired(now)
        chats.forEach { rewindSummary(it, doomed.filter { row -> row.chatId == it }.map { row -> row.id }) }
        return PurgeResult.of(deleted, attachments)
    }

    @Query("SELECT id, chat_id FROM messages WHERE expires_at IS NOT NULL AND expires_at <= :now")
    protected abstract suspend fun expiredIds(now: Instant): List<DoomedMessageRef>

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    protected abstract suspend fun deleteByIds(ids: List<Ulid>): Int

    /** Delete-for-me of a selection (multi-select batch action). */
    @Transaction
    open suspend fun deleteForMe(ids: List<Ulid>): PurgeResult {
        if (ids.isEmpty()) return PurgeResult.EMPTY
        val attachments = attachmentsOf(ids)
        val chats = forgetUnread(ids)
        val deleted = deleteByIds(ids)
        chats.forEach { rewindSummary(it, ids) }
        return PurgeResult.of(deleted, attachments)
    }

    @Query("SELECT DISTINCT chat_id FROM messages WHERE id IN (:ids)")
    protected abstract suspend fun chatsOf(ids: List<Ulid>): List<Ulid>

    /** Takes the messages about to be deleted out of their chats' unread counters; returns those chats. */
    private suspend fun forgetUnread(ids: List<Ulid>): List<Ulid> {
        if (ids.isEmpty()) return emptyList()
        val chats = chatsOf(ids)
        chats.forEach { chatId ->
            val unread = unreadAmong(chatId, ids, MessageType.SYSTEM)
            if (unread > 0) lowerUnread(chatId, unread)
        }
        return chats
    }

    /** How many of [ids] are among the chat's unread messages (the last `unread_count` received in the timeline). */
    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT id FROM messages
            WHERE chat_id = :chatId AND is_outgoing = 0 AND type != :notice AND thread_root_id IS NULL
            ORDER BY local_id DESC LIMIT COALESCE((SELECT unread_count FROM chats WHERE id = :chatId), 0)
        ) WHERE id IN (:ids)
        """,
    )
    protected abstract suspend fun unreadAmong(chatId: Ulid, ids: List<Ulid>, notice: MessageType): Int

    @Query(
        """
        UPDATE chats SET unread_count = MAX(unread_count - :count, 0),
            unread_mention_count = MIN(unread_mention_count, MAX(unread_count - :count, 0))
        WHERE id = :chatId
        """,
    )
    protected abstract suspend fun lowerUnread(chatId: Ulid, count: Int)

    /**
     * When the chat's last message was one of the deleted [ids], the preview falls back to the newest message still
     * in the timeline. A chat with none left keeps its place in the list.
     */
    @Query(
        """
        UPDATE chats SET
            last_message_id = (
                SELECT id FROM messages WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL
                ORDER BY timestamp DESC, local_id DESC LIMIT 1
            ),
            last_message_at = COALESCE((
                SELECT timestamp FROM messages WHERE chat_id = :chatId AND thread_root_id IS NULL AND scheduled_at IS NULL
                ORDER BY timestamp DESC, local_id DESC LIMIT 1
            ), last_message_at)
        WHERE id = :chatId AND last_message_id IN (:ids)
        """,
    )
    protected abstract suspend fun rewindSummary(chatId: Ulid, ids: List<Ulid>)

    // endregion
    // region Live location (Phase 115)

    @Query(
        """
        UPDATE message_locations SET latitude = :latitude, longitude = :longitude, accuracy_meters = :accuracyMeters,
            heading_degrees = :headingDegrees, updated_at = :at
        WHERE message_id = :messageId AND is_live = 1 AND (live_until IS NULL OR live_until > :at)
        """,
    )
    abstract suspend fun updateLiveLocation(
        messageId: Ulid,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float?,
        headingDegrees: Float?,
        at: Instant,
    ): Int

    @Query("UPDATE message_locations SET is_live = 0, live_until = :at, updated_at = :at WHERE message_id = :messageId")
    abstract suspend fun stopLiveLocation(messageId: Ulid, at: Instant): Int

    @Query("SELECT * FROM message_locations WHERE is_live = 1 AND (live_until IS NULL OR live_until > :now)")
    abstract fun observeActiveLiveLocations(now: Instant): Flow<List<MessageLocationEntity>>

    @Query("SELECT * FROM message_locations WHERE message_id = :messageId")
    abstract suspend fun location(messageId: Ulid): MessageLocationEntity?

    @Query("SELECT * FROM message_locations WHERE message_id = :messageId")
    abstract fun observeLocation(messageId: Ulid): Flow<MessageLocationEntity?>

    @Query("UPDATE message_locations SET map_thumbnail_path = :path WHERE message_id = :messageId")
    abstract suspend fun setMapThumbnail(messageId: Ulid, path: String): Int

    // endregion
}

/** An incoming message as a receipt refers to it. */
data class ReceivedMessageRef(
    @ColumnInfo(name = "id") val id: Ulid,
    @ColumnInfo(name = "chat_id") val chatId: Ulid,
    @ColumnInfo(name = "sender_user_id") val senderUserId: String,
)

/** A message about to be deleted, and the chat it is in. */
data class DoomedMessageRef(
    @ColumnInfo(name = "id") val id: Ulid,
    @ColumnInfo(name = "chat_id") val chatId: Ulid,
)
