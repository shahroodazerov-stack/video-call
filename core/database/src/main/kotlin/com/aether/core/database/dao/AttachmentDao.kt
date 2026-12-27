package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentChunkEntity
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.ChunkState
import com.aether.core.database.model.TransferState
import com.aether.core.database.relation.AttachmentWithChunks
import com.aether.core.database.relation.ChatStorageUsage
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/** Media rows and the resumable 64KB chunk ledger (Phases 124/125/126/173). */
@Dao
abstract class AttachmentDao {
    @Upsert
    abstract suspend fun upsert(attachment: AttachmentEntity)

    @Query("SELECT * FROM attachments WHERE id = :id")
    abstract suspend fun get(id: Ulid): AttachmentEntity?

    /** Whether [id] arrived in an unanswered message request (never auto-downloaded). */
    @Query(
        """
        SELECT COALESCE(MAX(c.is_request), 0) FROM attachments a
        JOIN messages m ON m.id = a.message_id
        JOIN chats c ON c.id = m.chat_id
        WHERE a.id = :id
        """,
    )
    abstract suspend fun isInRequest(id: Ulid): Boolean

    @Query("SELECT * FROM attachments WHERE id = :id")
    abstract fun observe(id: Ulid): Flow<AttachmentEntity?>

    @Query("SELECT * FROM attachments WHERE message_id = :messageId ORDER BY position ASC")
    abstract fun observeForMessage(messageId: Ulid): Flow<List<AttachmentEntity>>

    @Transaction
    @Query("SELECT * FROM attachments WHERE id = :id")
    abstract fun observeWithChunks(id: Ulid): Flow<AttachmentWithChunks?>

    /** Transfers the upload/download manager should (re)start, oldest first. */
    @Query("SELECT * FROM attachments WHERE transfer_state IN (:states) ORDER BY created_at ASC")
    abstract suspend fun withStates(states: List<TransferState>): List<AttachmentEntity>

    @Query("SELECT * FROM attachments WHERE transfer_state IN (:states) ORDER BY created_at ASC")
    abstract fun observeWithStates(states: List<TransferState>): Flow<List<AttachmentEntity>>

    /** Ids of attachments in [state] written at or after [since] (new incoming media for the auto-download policy). */
    @Query("SELECT id FROM attachments WHERE transfer_state = :state AND created_at >= :since")
    abstract fun observeIdsInStateSince(state: TransferState, since: Instant): Flow<List<Ulid>>

    /** Content dedup: an already-uploaded copy of the same plaintext can be forwarded without re-uploading. */
    @Query("SELECT * FROM attachments WHERE sha256 = :sha256 AND remote_id IS NOT NULL LIMIT 1")
    abstract suspend fun findUploadedBySha256(sha256: ByteArray): AttachmentEntity?

    @Query("UPDATE attachments SET transfer_state = :state, transferred_bytes = :transferredBytes, updated_at = :at WHERE id = :id")
    abstract suspend fun updateTransfer(id: Ulid, state: TransferState, transferredBytes: Long, at: Instant): Int

    @Query("UPDATE attachments SET remote_id = :remoteId, transfer_state = :state, updated_at = :at WHERE id = :id")
    abstract suspend fun setRemote(id: Ulid, remoteId: String, state: TransferState, at: Instant): Int

    @Query("UPDATE attachments SET local_path = :localPath, updated_at = :at WHERE id = :id")
    abstract suspend fun setLocalPath(id: Ulid, localPath: String?, at: Instant): Int

    @Query("UPDATE attachments SET micro_preview_path = :path, updated_at = :at WHERE id = :id")
    abstract suspend fun setMicroPreviewPath(id: Ulid, path: String?, at: Instant): Int

    @Query("UPDATE attachments SET transcription = :transcription, updated_at = :at WHERE id = :id")
    abstract suspend fun setTranscription(id: Ulid, transcription: String?, at: Instant): Int

    /**
     * "Clear media cache while keeping text": forgets local files of a chat; rows remain downloadable. A file the
     * server has no copy of (still waiting to upload) is the only copy there is, so its row is left alone.
     */
    @Query(
        """
        UPDATE attachments SET local_path = NULL, micro_preview_path = NULL, transferred_bytes = 0,
            transfer_state = 4, updated_at = :at
        WHERE local_path IS NOT NULL AND remote_id IS NOT NULL AND size_bytes >= :minSizeBytes
          AND message_id IN (SELECT id FROM messages WHERE chat_id = :chatId)
        """,
    )
    abstract suspend fun clearLocalFiles(chatId: Ulid, minSizeBytes: Long, at: Instant): Int

    /** The files [clearLocalFiles] is about to forget. */
    @Query(
        """
        SELECT local_path FROM attachments
        WHERE local_path IS NOT NULL AND remote_id IS NOT NULL AND size_bytes >= :minSizeBytes
          AND message_id IN (SELECT id FROM messages WHERE chat_id = :chatId)
        """,
    )
    abstract suspend fun clearablePathsOf(chatId: Ulid, minSizeBytes: Long): List<String>

    @Query(
        """
        SELECT local_path FROM attachments
        WHERE local_path IS NOT NULL AND size_bytes >= :minSizeBytes AND message_id IN (SELECT id FROM messages WHERE chat_id = :chatId)
        """,
    )
    abstract suspend fun localPathsOf(chatId: Ulid, minSizeBytes: Long): List<String>

    /** Those of [paths] some attachment still shows: a forwarded message shares its files with the original. */
    @Query(
        """
        SELECT local_path FROM attachments WHERE local_path IN (:paths)
        UNION SELECT micro_preview_path FROM attachments WHERE micro_preview_path IN (:paths)
        """,
    )
    abstract suspend fun pathsInUse(paths: List<String>): List<String>

    @Query(
        """
        SELECT m.chat_id AS chat_id, SUM(a.size_bytes) AS bytes, COUNT(*) AS files
        FROM attachments a JOIN messages m ON m.id = a.message_id
        WHERE a.local_path IS NOT NULL
        GROUP BY m.chat_id ORDER BY bytes DESC
        """,
    )
    abstract fun observeStorageByChat(): Flow<List<ChatStorageUsage>>

    // region Chunk ledger

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertChunks(chunks: List<AttachmentChunkEntity>)

    /**
     * Creates the chunk ledger for a transfer of [sizeBytes] split into [chunkSize]-byte chunks (idempotent: existing
     * chunk rows keep their state, so a restart resumes instead of starting over).
     */
    @Transaction
    open suspend fun prepareChunks(attachmentId: Ulid, sizeBytes: Long, chunkSize: Int, at: Instant): Int {
        require(chunkSize > 0) { "chunk size must be positive" }
        val total = ((sizeBytes + chunkSize - 1) / chunkSize).toInt()
        val chunks = (0 until total).map { index ->
            val size = if (index == total - 1) (sizeBytes - index.toLong() * chunkSize).toInt() else chunkSize
            AttachmentChunkEntity(attachmentId, index, ChunkState.PENDING, size, updatedAt = at)
        }
        insertChunks(chunks)
        setTotalChunks(attachmentId, total, chunkSize, at)
        return total
    }

    @Query("UPDATE attachments SET total_chunks = :total, chunk_size = :chunkSize, updated_at = :at WHERE id = :id")
    protected abstract suspend fun setTotalChunks(id: Ulid, total: Int, chunkSize: Int, at: Instant)

    @Query("SELECT * FROM attachment_chunks WHERE attachment_id = :attachmentId ORDER BY chunk_index ASC")
    abstract suspend fun chunks(attachmentId: Ulid): List<AttachmentChunkEntity>

    /** Chunks still to transfer, in order — the exact resume point after a 2G drop or process death. */
    @Query(
        """
        SELECT * FROM attachment_chunks WHERE attachment_id = :attachmentId AND state != 3
        ORDER BY chunk_index ASC LIMIT :limit
        """,
    )
    abstract suspend fun pendingChunks(attachmentId: Ulid, limit: Int): List<AttachmentChunkEntity>

    @Query(
        """
        UPDATE attachment_chunks SET state = :state, sha256 = COALESCE(:sha256, sha256),
            attempts = attempts + CASE WHEN :state = 4 THEN 1 ELSE 0 END, updated_at = :at
        WHERE attachment_id = :attachmentId AND chunk_index = :chunkIndex
        """,
    )
    abstract suspend fun markChunk(attachmentId: Ulid, chunkIndex: Int, state: ChunkState, sha256: ByteArray?, at: Instant): Int

    /** Marks a chunk done and advances the attachment's byte progress in one transaction. */
    @Transaction
    open suspend fun completeChunk(attachmentId: Ulid, chunkIndex: Int, sha256: ByteArray?, at: Instant): Long {
        markChunk(attachmentId, chunkIndex, ChunkState.DONE, sha256, at)
        val done = doneBytes(attachmentId)
        setTransferredBytes(attachmentId, done, at)
        return done
    }

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM attachment_chunks WHERE attachment_id = :attachmentId AND state = 3")
    abstract suspend fun doneBytes(attachmentId: Ulid): Long

    @Query("UPDATE attachments SET transferred_bytes = :bytes, updated_at = :at WHERE id = :id")
    protected abstract suspend fun setTransferredBytes(id: Ulid, bytes: Long, at: Instant)

    /** After process death, in-flight chunks are unknown: put them back in the queue. */
    @Query("UPDATE attachment_chunks SET state = 1, updated_at = :at WHERE state = 2")
    abstract suspend fun resetInFlightChunks(at: Instant): Int

    @Query("DELETE FROM attachment_chunks WHERE attachment_id = :attachmentId")
    abstract suspend fun deleteChunks(attachmentId: Ulid): Int

    // endregion
}
