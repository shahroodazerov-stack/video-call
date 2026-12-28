package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.ImmutableBytes
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxState
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * Durable outgoing queue (Phase 068). Entries drain by priority lane, then ULID (FIFO within a lane). Claiming
 * moves entries to IN_FLIGHT atomically so concurrent workers never send the same entry twice; acknowledged
 * entries are deleted.
 */
@Dao
abstract class OutboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun enqueue(entry: OutboxEntity)

    /** Idempotent enqueue: returns `false` if an entry with the same idempotency key already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertIgnoring(entry: OutboxEntity): Long

    open suspend fun enqueueIfAbsent(entry: OutboxEntity): Boolean = insertIgnoring(entry) != -1L

    @Query("SELECT * FROM outbox WHERE id = :id")
    abstract suspend fun get(id: Ulid): OutboxEntity?

    @Query(
        """
        SELECT * FROM outbox WHERE state IN (1, 4) AND next_attempt_at <= :now
        ORDER BY priority ASC,
            CASE WHEN (attempts = 0 OR (attempts = 1 AND
                (last_error_code IS NULL OR last_error_code IN ('IO', 'TIMEOUT')))
                OR (attempts = 2 AND last_error_code = 'IO'))
                AND idempotency_key = (SELECT value FROM db_meta WHERE `key` = 'outbox.urgent'
                    AND updated_at BETWEEN :now - 3599999 AND :now)
            THEN 0 ELSE 1 END, id ASC LIMIT :limit
        """,
    )
    abstract suspend fun ready(now: Instant, limit: Int): List<OutboxEntity>

    /** Include claimed work during cold start, before the path has any fresh rate samples. */
    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM outbox WHERE kind = :kind
            AND (state = 2 OR (state IN (1, 4) AND next_attempt_at <= :now))
            AND (created_at <= :through OR idempotency_key = (
                SELECT value FROM db_meta WHERE `key` = 'outbox.urgent' AND updated_at BETWEEN :now - 3599999 AND :now
            ))
        )
        """,
    )
    abstract suspend fun precedesUpload(kind: OutboxKind, through: Instant, now: Instant): Boolean

    @Query(
        """
        SELECT * FROM outbox WHERE state IN (1, 4) AND next_attempt_at <= :now
        AND kind = :kind ORDER BY priority ASC, id ASC LIMIT :limit
        """,
    )
    abstract suspend fun dueOfKind(now: Instant, kind: OutboxKind, limit: Int): List<OutboxEntity>

    /** A full page of older texts must not hide a due receipt from the independent sender. */
    @Query(
        """
        SELECT * FROM outbox WHERE state IN (1, 4) AND next_attempt_at <= :now
        AND kind IN (:kinds) ORDER BY priority ASC, id ASC LIMIT 1
        """,
    )
    abstract suspend fun firstDueOfKinds(now: Instant, kinds: List<OutboxKind>): OutboxEntity?

    /**
     * One hour from enqueue for the first claim and one transport retry or crash reset.
     * If the second attempt lost the connection, give it one more turn after backoff.
     * A second timeout alone cannot renew preference on the same stalled stream.
     * Older items stay queued in ordinary order. Never change the relay identity, due time or priority lane.
     */
    @Query("INSERT OR REPLACE INTO db_meta (`key`, value, updated_at) VALUES ('outbox.urgent', :operation, :at)")
    abstract suspend fun preferCheckIn(operation: String, at: Instant)

    @Query("UPDATE outbox SET state = 2, attempts = attempts + 1, updated_at = :at WHERE id IN (:ids) AND state IN (1, 4)")
    protected abstract suspend fun markInFlight(ids: List<Ulid>, at: Instant): Int

    @Query("SELECT value FROM db_meta WHERE `key` = 'outbox.urgent' AND updated_at BETWEEN :now - 3599999 AND :now")
    abstract suspend fun preferredCheckIn(now: Instant): String?

    /** Atomically takes up to [limit] ready entries and marks them IN_FLIGHT. */
    @Transaction
    open suspend fun claim(now: Instant, limit: Int): List<OutboxEntity> {
        val batch = ready(now, limit)
        if (batch.isEmpty()) return batch
        markInFlight(batch.map { it.id }, now)
        return batch.map { it.copy(state = OutboxState.IN_FLIGHT, attempts = it.attempts + 1, updatedAt = now) }
    }

    /** Reserve the exact reviewed row. Concurrent cancellation, edits and changes of due time win. */
    @Query(
        """
        UPDATE outbox SET state = 2, attempts = attempts + 1, updated_at = :now
        WHERE id = :id AND payload = :payload AND state IN (1, 4) AND next_attempt_at <= :now
        """,
    )
    abstract suspend fun reserveLocal(id: Ulid, payload: ImmutableBytes, now: Instant): Int

    /** Server acknowledged (idempotency key accepted): the entry is done. */
    @Query("DELETE FROM outbox WHERE id IN (:ids)")
    abstract suspend fun acknowledge(ids: List<Ulid>): Int

    @Query("UPDATE outbox SET state = 4, next_attempt_at = :nextAttemptAt, last_error_code = :errorCode, updated_at = :at WHERE id = :id")
    abstract suspend fun scheduleRetry(id: Ulid, nextAttemptAt: Instant, errorCode: String?, at: Instant): Int

    @Query("UPDATE outbox SET state = 5, last_error_code = :errorCode, updated_at = :at WHERE id = :id")
    abstract suspend fun markPermanentFailure(id: Ulid, errorCode: String, at: Instant): Int

    /** Manual "retry" on a failed bubble. */
    @Query("UPDATE outbox SET state = 1, next_attempt_at = :at, last_error_code = NULL, updated_at = :at WHERE id = :id AND state = 5")
    abstract suspend fun retryNow(id: Ulid, at: Instant): Int

    /** On process start / network regained: in-flight entries without an ack are resent (server dedupes). */
    @Query("UPDATE outbox SET state = 1, updated_at = :at WHERE state = 2")
    abstract suspend fun resetInFlight(at: Instant): Int

    /** Network regained: retry everything now instead of waiting out the backoff. */
    @Query("UPDATE outbox SET next_attempt_at = :at WHERE state IN (1, 4) AND next_attempt_at > :at")
    abstract suspend fun expediteAll(at: Instant): Int

    /** Earliest time something becomes sendable, for scheduling the WorkManager wake-up. */
    @Query("SELECT MIN(next_attempt_at) FROM outbox WHERE state IN (1, 4)")
    abstract suspend fun nextAttemptAt(): Instant?

    @Query("SELECT COUNT(*) FROM outbox WHERE state IN (1, 2, 4)")
    abstract fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM outbox WHERE chat_id = :chatId ORDER BY id ASC")
    abstract fun observeForChat(chatId: Ulid): Flow<List<OutboxEntity>>

    /** The queued operations of one [kind] that carry or act on [messageId]. */
    @Query("SELECT * FROM outbox WHERE target_message_id = :messageId AND kind = :kind")
    abstract suspend fun forMessage(messageId: Ulid, kind: OutboxKind): List<OutboxEntity>

    @Query("UPDATE outbox SET payload = :payload, updated_at = :at WHERE id = :id")
    abstract suspend fun setPayload(id: Ulid, payload: ImmutableBytes, at: Instant): Int

    /** Cancels queued operations for a message (e.g. a scheduled send deleted from the tray). */
    @Query("DELETE FROM outbox WHERE target_message_id = :messageId AND kind = :kind AND state != 2")
    abstract suspend fun cancel(messageId: Ulid, kind: OutboxKind): Int

    @Query("UPDATE outbox SET next_attempt_at = :at, updated_at = :at WHERE target_message_id = :messageId AND kind = :kind")
    abstract suspend fun reschedule(messageId: Ulid, kind: OutboxKind, at: Instant): Int
}
