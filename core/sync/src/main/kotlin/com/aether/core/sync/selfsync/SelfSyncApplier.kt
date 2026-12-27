package com.aether.core.sync.selfsync

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.DraftDao
import com.aether.core.database.dao.FolderDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.StarDao
import com.aether.core.database.entity.ChatFolderEntity
import com.aether.core.database.entity.DraftEntity
import com.aether.core.database.entity.StarredMessageEntity
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.SelfSync
import com.aether.core.sync.crdt.HybridLogicalClock
import com.google.protobuf.ByteString
import java.time.Instant

/**
 * Applies `SelfSync` ops from the user's other devices (Phase 166), last-writer-wins by the op's HLC. Callers must
 * only hand it envelopes whose authenticated sender is this account. Runs inside the sync engine's batch
 * transaction; [purgeFiles] receives the decrypted media left behind by a delete-for-me.
 */
@Suppress("LongParameterList")
class SelfSyncApplier(
    private val chats: ChatDao,
    private val refs: ChatRefs,
    private val messages: MessageDao,
    private val stars: StarDao,
    private val drafts: DraftDao,
    private val folders: FolderDao,
    private val hlc: HybridLogicalClock,
    private val blocks: SyncedBlockList? = null,
    private val purgeFiles: suspend (List<String>) -> Unit = {},
) {
    /** Returns true if [op] changed local state. [operationId] is the envelope id, whose HLC backs up a missing stamp. */
    suspend fun apply(op: SelfSync, operationId: Ulid): Boolean {
        val stamp = op.hlc.takeIf { it > 0 } ?: HybridLogicalClock.of(operationId)
        hlc.observe(stamp)
        val at = Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp))
        return runCatching {
            when (op.opCase) {
                SelfSync.OpCase.READ -> read(op.read, stamp)
                SelfSync.OpCase.CHAT_STATE -> chatState(op.chatState, at, stamp)
                SelfSync.OpCase.STAR -> star(op.star, at, stamp)
                SelfSync.OpCase.DELETE_FOR_ME -> deleteForMe(op.deleteForMe)
                SelfSync.OpCase.DRAFT -> draft(op.draft, at, stamp)
                SelfSync.OpCase.FOLDER -> folder(op.folder, at, stamp)
                SelfSync.OpCase.BLOCK -> block(op.block, stamp)
                SelfSync.OpCase.OP_NOT_SET, null -> false
            }
        }.getOrElse { error ->
            // A malformed id from our own device is dropped rather than wedging the inbound batch.
            if (error is IllegalArgumentException) {
                SafeLogger.w(TAG, error) { "dropping malformed self-sync op ${op.opCase}" }
                false
            } else {
                throw error
            }
        }
    }

    private suspend fun block(block: SelfSync.Block, stamp: Long): Boolean {
        val userId = block.userId.toUlidOrNull()?.toString() ?: return false
        return blocks?.applyRemote(userId, block.blocked, stamp) ?: false
    }

    private suspend fun read(read: SelfSync.ReadUpTo, stamp: Long): Boolean {
        val chatId = refs.resolve(read.chat) ?: return false
        val messageId = read.messageId.toUlidOrNull() ?: return false
        val at = Instant.ofEpochMilli(read.readAt.takeIf { it > 0 } ?: HybridLogicalClock.physicalMillis(stamp))
        val applied = chats.applyRemoteRead(chatId, messageId, at, stamp) > 0
        if (applied) messages.startDisappearingTimers(chatId, upTo = at, now = at)
        return applied
    }

    private suspend fun chatState(state: SelfSync.ChatState, at: Instant, stamp: Long): Boolean {
        val chatId = refs.resolve(state.chat) ?: return false
        return chats.applyRemoteState(
            id = chatId,
            pinnedAt = state.pinnedAt.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
            archived = state.archived,
            mutedUntil = state.mutedUntil.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
            notifyOnMentions = state.notifyOnMentions,
            markedUnread = state.markedUnread,
            at = at,
            hlc = stamp,
        ) > 0
    }

    private suspend fun star(star: SelfSync.Star, at: Instant, stamp: Long): Boolean =
        WireIds.unpackIds(star.messageIds).count { id ->
            val current = stars.getStar(id)
            when {
                current != null && current.hlc >= stamp -> false
                star.starred -> messages.get(id)?.let { stars.star(StarredMessageEntity(id, at, stamp)) } != null
                else -> current != null && stars.unstar(id) > 0
            }
        } > 0

    private suspend fun deleteForMe(delete: SelfSync.DeleteForMe): Boolean {
        val purge = messages.deleteForMe(WireIds.unpackIds(delete.messageIds))
        if (purge.localFiles.isNotEmpty()) purgeFiles(purge.localFiles)
        return purge.deletedMessages > 0
    }

    private suspend fun draft(draft: SelfSync.Draft, at: Instant, stamp: Long): Boolean {
        val chatId = refs.resolve(draft.chat) ?: return false
        val current = drafts.get(chatId)
        if (current != null && current.hlc >= stamp) return false
        val replyTo = draft.replyTo.ulidOrNull()
        if (draft.text.isBlank() && replyTo == null) return current != null && drafts.delete(chatId) > 0
        drafts.upsert(DraftEntity(chatId, draft.text, replyTo, updatedAt = at, hlc = stamp))
        return true
    }

    private suspend fun folder(folder: SelfSync.Folder, at: Instant, stamp: Long): Boolean {
        val id = folder.folderId.toUlidOrNull() ?: return false
        val current = folders.get(id)
        if (current != null && (current.isSystem || current.hlc >= stamp)) return false
        if (folder.deleted) return current != null && folders.delete(id) > 0
        folders.upsert(
            ChatFolderEntity(
                id = id,
                name = folder.name,
                emoji = folder.emoji.takeIf { it.isNotBlank() },
                position = folder.position,
                includeRules = folder.includeRules,
                excludeRules = folder.excludeRules,
                createdAt = current?.createdAt ?: at,
                updatedAt = at,
                hlc = stamp,
            ),
        )
        return true
    }

    private fun ByteString.ulidOrNull(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()

    private companion object {
        const val TAG = "SelfSync"
    }
}
