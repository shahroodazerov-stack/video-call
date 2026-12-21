package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.model.MemberStatus
import com.aether.core.sync.groups.SelfUserId
import java.time.Instant
import javax.inject.Inject

/**
 * Removes a conversation's history from this device only (nothing is sent; the other side keeps their copy).
 * Downloaded and sent media files are shredded as well, so "deleted" also means gone from storage.
 */
class ChatHistoryEraser @Inject constructor(
    private val chats: ChatDao,
    private val attachments: AttachmentDao,
    private val groups: GroupDao,
    private val shredder: SecureFileShredder,
    private val self: SelfUserId,
    private val clock: Clock,
) {
    /** Deletes every message (and its media) but keeps the chat, its settings and its place in the list. */
    suspend fun clearHistory(chatId: Ulid) {
        val files = attachments.localPathsOf(chatId, minSizeBytes = 0)
        chats.clearHistory(chatId, Instant.ofEpochMilli(clock.nowMillis()))
        shredder.shred(files)
    }

    /**
     * Deletes the chat with everything in it. A group can only be deleted after leaving it (while a member, new
     * messages would just recreate it); returns false then, or when the chat doesn't exist.
     */
    suspend fun deleteChat(chatId: Ulid): Boolean {
        chats.get(chatId) ?: return false
        val group = groups.getByChat(chatId)
        if (group != null && groups.member(group.id, self())?.status == MemberStatus.ACTIVE) return false
        val files = attachments.localPathsOf(chatId, minSizeBytes = 0)
        val deleted = chats.delete(chatId) > 0
        if (deleted) shredder.shred(files)
        return deleted
    }
}
