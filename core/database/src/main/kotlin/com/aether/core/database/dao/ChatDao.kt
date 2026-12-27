package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.BroadcastMemberEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.relation.ChatListItem
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/** Chat rows and the Home hub projections (pinned first, then most recent activity). */
@Dao
abstract class ChatDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insert(chat: ChatEntity)

    @Upsert
    abstract suspend fun upsert(chat: ChatEntity)

    @Query("SELECT * FROM chats WHERE id = :id")
    abstract suspend fun get(id: Ulid): ChatEntity?

    @Query("SELECT * FROM chats WHERE id = :id")
    abstract fun observe(id: Ulid): Flow<ChatEntity?>

    @Transaction
    @Query("SELECT * FROM chats WHERE id = :id")
    abstract fun observeListItem(id: Ulid): Flow<ChatListItem?>

    @Query("SELECT * FROM chats WHERE type = 1 AND peer_user_id = :peerUserId")
    abstract suspend fun findDirectChat(peerUserId: String): ChatEntity?

    /**
     * Peers of the most recently active accepted 1:1 chats, excluding blocked users: who our own online/offline
     * presence is announced to.
     */
    @Query(
        "SELECT c.peer_user_id FROM chats c LEFT JOIN users u ON u.id = c.peer_user_id " +
            "WHERE c.type = 1 AND c.peer_user_id IS NOT NULL AND c.is_request = 0 AND COALESCE(u.is_blocked, 0) = 0 " +
            "ORDER BY c.last_message_at IS NULL, c.last_message_at DESC LIMIT :limit",
    )
    abstract suspend fun recentDirectPeers(limit: Int): List<String>

    /** Returns the 1:1 chat with [peerUserId], creating it from [create] when absent (race-free). */
    @Transaction
    open suspend fun getOrCreateDirectChat(peerUserId: String, create: () -> ChatEntity): ChatEntity =
        findDirectChat(peerUserId) ?: create().also {
            require(it.peerUserId == peerUserId) { "created chat must target $peerUserId" }
            insert(it)
        }

    @Query("SELECT user_id FROM broadcast_members WHERE chat_id = :chatId ORDER BY user_id")
    abstract suspend fun broadcastMembers(chatId: Ulid): List<String>

    @Query("SELECT COUNT(*) FROM broadcast_members WHERE chat_id = :chatId")
    abstract fun observeBroadcastSize(chatId: Ulid): Flow<Int>

    @Query("DELETE FROM broadcast_members WHERE chat_id = :chatId")
    protected abstract suspend fun clearBroadcastMembers(chatId: Ulid)

    @Insert
    protected abstract suspend fun insertBroadcastMembers(members: List<BroadcastMemberEntity>)

    @Transaction
    open suspend fun setBroadcastMembers(chatId: Ulid, userIds: Collection<String>) {
        clearBroadcastMembers(chatId)
        insertBroadcastMembers(userIds.distinct().map { BroadcastMemberEntity(chatId, it) })
    }

    /**
     * Main chat list (or the Archive when [archived]); vault chats are included only when [includeLocked] (after
     * biometric unlock). Message requests are never listed here: they have their own list ([observeRequests]).
     */
    @Transaction
    @Query(
        """
        SELECT * FROM chats
        WHERE is_archived = :archived AND (:includeLocked OR is_locked = 0) AND is_request = 0
        ORDER BY (pinned_at IS NULL), pinned_at DESC, COALESCE(last_message_at, created_at) DESC
        """,
    )
    abstract fun observeChatList(archived: Boolean, includeLocked: Boolean): Flow<List<ChatListItem>>

    /**
     * Vault chats owned by one vault profile (Phase 086): locked chats that are members of that profile's hidden
     * folder, so a decoy PIN never reveals the real profile's chats.
     */
    @Transaction
    @Query(
        """
        SELECT c.* FROM chats c
        JOIN chat_folder_members fm ON fm.chat_id = c.id AND fm.folder_id = :folderId AND fm.is_excluded = 0
        WHERE c.is_locked = 1
        ORDER BY (c.pinned_at IS NULL), c.pinned_at DESC, COALESCE(c.last_message_at, c.created_at) DESC
        """,
    )
    abstract fun observeVaultOf(folderId: Ulid): Flow<List<ChatListItem>>

    /** Global search (Phase 088): groups, communities and channels whose title has a word starting with [prefix]. */
    @Transaction
    @Query(
        """
        SELECT * FROM chats
        WHERE is_locked = 0 AND type IN (2, 3, 4) AND title IS NOT NULL
          AND (title LIKE :prefix || '%' ESCAPE '\' OR title LIKE '% ' || :prefix || '%' ESCAPE '\')
        ORDER BY COALESCE(last_message_at, created_at) DESC
        LIMIT :limit
        """,
    )
    abstract suspend fun searchByTitle(prefix: String, limit: Int): List<ChatListItem>

    /** Vault chat ids, so global results never reveal hidden chats. */
    @Query("SELECT id FROM chats WHERE is_locked = 1")
    abstract suspend fun lockedIds(): List<Ulid>

    /** History transfer (Phase 165): every chat outside the Vault, oldest first. */
    @Query("SELECT * FROM chats WHERE is_locked = 0 ORDER BY created_at, id")
    abstract suspend fun transferable(): List<ChatEntity>

    /** Hidden Vault contents (Phase 054). */
    @Transaction
    @Query("SELECT * FROM chats WHERE is_locked = 1 ORDER BY COALESCE(last_message_at, created_at) DESC")
    abstract fun observeVault(): Flow<List<ChatListItem>>

    /**
     * Chats of a smart folder. A chat is listed when it is explicitly added, or matches any include rule, and is
     * neither explicitly excluded nor matching an exclude rule. Vault chats never appear in folders; archived chats
     * only if the folder includes ARCHIVED. Bit values mirror [com.aether.core.database.entity.FolderRules]:
     * CONTACTS=1, NON_CONTACTS=2, GROUPS=4, CHANNELS=8, MUTED=16, UNREAD=32, ARCHIVED=64.
     */
    @Transaction
    @Query(
        """
        SELECT c.* FROM chats c JOIN chat_folders f ON f.id = :folderId
        LEFT JOIN chat_folder_members fm ON fm.folder_id = f.id AND fm.chat_id = c.id
        LEFT JOIN users u ON u.id = c.peer_user_id
        WHERE c.is_locked = 0 AND c.is_request = 0
          AND (c.is_archived = 0 OR (f.include_rules & 64) != 0)
          AND (fm.is_excluded IS NULL OR fm.is_excluded = 0)
          AND (
                fm.is_excluded = 0
             OR ((f.include_rules & 1) != 0 AND c.type = 1 AND u.is_contact = 1)
             OR ((f.include_rules & 2) != 0 AND c.type = 1 AND COALESCE(u.is_contact, 0) = 0)
             OR ((f.include_rules & 4) != 0 AND c.type IN (2, 4))
             OR ((f.include_rules & 8) != 0 AND c.type = 3)
             OR ((f.include_rules & 16) != 0 AND c.muted_until IS NOT NULL AND c.muted_until > :now)
             OR ((f.include_rules & 32) != 0 AND (c.unread_count > 0 OR c.is_marked_unread = 1))
             OR ((f.include_rules & 64) != 0 AND c.is_archived = 1)
          )
          AND NOT (
                ((f.exclude_rules & 1) != 0 AND c.type = 1 AND u.is_contact = 1)
             OR ((f.exclude_rules & 2) != 0 AND c.type = 1 AND COALESCE(u.is_contact, 0) = 0)
             OR ((f.exclude_rules & 4) != 0 AND c.type IN (2, 4))
             OR ((f.exclude_rules & 8) != 0 AND c.type = 3)
             OR ((f.exclude_rules & 16) != 0 AND c.muted_until IS NOT NULL AND c.muted_until > :now)
             OR ((f.exclude_rules & 32) != 0 AND (c.unread_count > 0 OR c.is_marked_unread = 1))
          )
        ORDER BY (c.pinned_at IS NULL), c.pinned_at DESC, COALESCE(c.last_message_at, c.created_at) DESC
        """,
    )
    abstract fun observeFolder(folderId: Ulid, now: Instant): Flow<List<ChatListItem>>

    /** Badge total: unread chats that are neither muted, archived nor locked. */
    @Query(
        """
        SELECT COALESCE(SUM(unread_count), 0) FROM chats
        WHERE is_archived = 0 AND is_locked = 0 AND is_request = 0 AND (muted_until IS NULL OR muted_until <= :now)
        """,
    )
    abstract fun observeTotalUnread(now: Instant): Flow<Int>

    /** Message requests (1:1 chats started by non-contacts), newest first. */
    @Transaction
    @Query("SELECT * FROM chats WHERE is_request = 1 AND is_locked = 0 ORDER BY COALESCE(last_message_at, created_at) DESC")
    abstract fun observeRequests(): Flow<List<ChatListItem>>

    @Query("SELECT COUNT(*) FROM chats WHERE is_request = 1 AND is_locked = 0")
    abstract fun observeRequestCount(): Flow<Int>

    /** Accepting a request moves the chat into the inbox. */
    @Query("UPDATE chats SET is_request = 0, updated_at = :at WHERE id = :id")
    abstract suspend fun acceptRequest(id: Ulid, at: Instant): Int

    /** Chats with unread incoming messages; message notifications of every other chat are stale (Phase 179). */
    @Query("SELECT id FROM chats WHERE unread_count > 0")
    abstract fun observeUnreadIds(): Flow<List<Ulid>>

    /** Chats with per-chat screen security on; the window owner keeps FLAG_SECURE while one is open (Phase 180). */
    @Query("SELECT id FROM chats WHERE is_screen_secure = 1")
    abstract fun observeScreenSecureIds(): Flow<List<Ulid>>

    @Query("SELECT COUNT(*) FROM chats WHERE is_archived = 1 AND is_locked = 0")
    abstract fun observeArchivedCount(): Flow<Int>

    // Multi-device state (LWW by HLC: a write only lands if it is newer than the last one applied).

    @Query("UPDATE chats SET is_archived = :archived, updated_at = :at, hlc = :hlc WHERE id = :id AND hlc < :hlc")
    abstract suspend fun setArchived(id: Ulid, archived: Boolean, at: Instant, hlc: Long): Int

    @Query("UPDATE chats SET pinned_at = :pinnedAt, updated_at = :at, hlc = :hlc WHERE id = :id AND hlc < :hlc")
    abstract suspend fun setPinned(id: Ulid, pinnedAt: Instant?, at: Instant, hlc: Long): Int

    @Query(
        """
        UPDATE chats SET muted_until = :mutedUntil, mute_mentions_override = :notifyOnMentions, updated_at = :at, hlc = :hlc
        WHERE id = :id AND hlc < :hlc
        """,
    )
    abstract suspend fun setMuted(id: Ulid, mutedUntil: Instant?, notifyOnMentions: Boolean, at: Instant, hlc: Long): Int

    @Query("UPDATE chats SET is_locked = :locked, updated_at = :at, hlc = :hlc WHERE id = :id AND hlc < :hlc")
    abstract suspend fun setLocked(id: Ulid, locked: Boolean, at: Instant, hlc: Long): Int

    @Query("UPDATE chats SET is_marked_unread = :markedUnread, updated_at = :at, hlc = :hlc WHERE id = :id AND hlc < :hlc")
    abstract suspend fun setMarkedUnread(id: Ulid, markedUnread: Boolean, at: Instant, hlc: Long): Int

    /** Clears unread counters up to [lastReadMessageId]. */
    @Query(
        """
        UPDATE chats SET unread_count = 0, unread_mention_count = 0, is_marked_unread = 0,
            last_read_message_id = :lastReadMessageId, last_read_at = :at, updated_at = :at, hlc = MAX(hlc, :hlc)
        WHERE id = :id AND (last_read_at IS NULL OR last_read_at <= :at)
        """,
    )
    abstract suspend fun markRead(id: Ulid, lastReadMessageId: Ulid?, at: Instant, hlc: Long): Int

    /**
     * A read position from another of the user's devices (Phase 166): moves the read marker forward only, and keeps
     * as unread the incoming messages this device holds past it (they may not have reached the other device yet).
     * The unary `+` counts them through the id index instead of reading the chat's whole history.
     */
    @Query(
        """
        UPDATE chats SET
            unread_count = (SELECT COUNT(*) FROM messages m WHERE +m.chat_id = :id AND m.is_outgoing = 0 AND m.id > :lastReadMessageId),
            unread_mention_count = CASE
                WHEN EXISTS(SELECT 1 FROM messages m WHERE +m.chat_id = :id AND m.is_outgoing = 0 AND m.id > :lastReadMessageId)
                THEN unread_mention_count ELSE 0 END,
            is_marked_unread = 0, last_read_message_id = :lastReadMessageId, last_read_at = :at, updated_at = :at,
            hlc = MAX(hlc, :hlc)
        WHERE id = :id AND (last_read_message_id IS NULL OR last_read_message_id < :lastReadMessageId)
        """,
    )
    abstract suspend fun applyRemoteRead(id: Ulid, lastReadMessageId: Ulid, at: Instant, hlc: Long): Int

    /** Pin, archive, mute and marked-unread state from another of the user's devices, applied last-writer-wins. */
    @Query(
        """
        UPDATE chats SET pinned_at = :pinnedAt, is_archived = :archived, muted_until = :mutedUntil,
            mute_mentions_override = :notifyOnMentions, is_marked_unread = :markedUnread, updated_at = :at, hlc = :hlc
        WHERE id = :id AND hlc < :hlc
        """,
    )
    @Suppress("LongParameterList")
    abstract suspend fun applyRemoteState(
        id: Ulid,
        pinnedAt: Instant?,
        archived: Boolean,
        mutedUntil: Instant?,
        notifyOnMentions: Boolean,
        markedUnread: Boolean,
        at: Instant,
        hlc: Long,
    ): Int

    @Query("SELECT * FROM chats WHERE type = 5 ORDER BY created_at LIMIT 1")
    abstract suspend fun findNoteToSelf(): ChatEntity?

    /**
     * Sets the chat's disappearing timer if [hlc] is newer than the stamp of the change that set the current one
     * (last writer wins); returns 1 if it was applied.
     */
    @Query(
        """
        UPDATE chats SET disappearing_timer_seconds = :seconds, disappearing_timer_hlc = :hlc, updated_at = :at
        WHERE id = :id AND disappearing_timer_hlc < :hlc
        """,
    )
    abstract suspend fun setDisappearingTimer(id: Ulid, seconds: Long?, hlc: Long, at: Instant): Int

    @Query("UPDATE chats SET is_screen_secure = :secure, updated_at = :at WHERE id = :id")
    abstract suspend fun setScreenSecure(id: Ulid, secure: Boolean, at: Instant): Int

    @Query("UPDATE chats SET theme_id = :themeId, wallpaper_id = :wallpaperId, updated_at = :at WHERE id = :id")
    abstract suspend fun setAppearance(id: Ulid, themeId: String?, wallpaperId: String?, at: Instant): Int

    @Query("UPDATE chats SET title = :title, updated_at = :at WHERE id = :id")
    abstract suspend fun setTitle(id: Ulid, title: String?, at: Instant): Int

    /** Deletes the chat and, through cascades, every message, attachment, draft, pin and outbox entry of it. */
    @Query("DELETE FROM chats WHERE id = :id")
    abstract suspend fun delete(id: Ulid): Int

    /** Clear history: removes messages but keeps the chat row and its settings. */
    @Transaction
    open suspend fun clearHistory(id: Ulid, at: Instant) {
        deleteMessagesOf(id)
        resetSummary(id, at)
    }

    @Query("DELETE FROM messages WHERE chat_id = :id")
    protected abstract suspend fun deleteMessagesOf(id: Ulid)

    @Query(
        """
        UPDATE chats SET last_message_id = NULL, last_message_at = NULL, unread_count = 0, unread_mention_count = 0,
            is_marked_unread = 0, updated_at = :at
        WHERE id = :id
        """,
    )
    protected abstract suspend fun resetSummary(id: Ulid, at: Instant)
}
