package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.PollOptionEntity
import com.aether.core.database.entity.PollVoteEntity
import com.aether.core.database.relation.PollOptionTally
import com.aether.core.database.relation.PollWithOptionsAndVotes
import java.time.Instant
import kotlinx.coroutines.flow.Flow

@Dao
abstract class PollDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertPoll(poll: PollEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertOptions(options: List<PollOptionEntity>)

    /** Creates a poll with its options (the owning POLL message must already exist). */
    @Transaction
    open suspend fun create(poll: PollEntity, options: List<String>) {
        require(options.size >= 2) { "a poll needs at least two options" }
        require(poll.correctOptionIndex == null || poll.correctOptionIndex in options.indices) { "quiz answer out of range" }
        insertPoll(poll)
        insertOptions(options.mapIndexed { i, text -> PollOptionEntity(poll.id, i, text) })
    }

    /** Puts back a poll another device of this account exported, votes included (Phase 165). */
    @Transaction
    open suspend fun restore(poll: PollEntity, options: List<PollOptionEntity>, votes: List<PollVoteEntity>) {
        insertPoll(poll)
        insertOptions(options)
        insertVotes(votes)
    }

    @Query("SELECT * FROM polls WHERE id = :id")
    abstract suspend fun get(id: Ulid): PollEntity?

    @Transaction
    @Query("SELECT * FROM polls WHERE id = :id")
    abstract fun observe(id: Ulid): Flow<PollWithOptionsAndVotes?>

    @Transaction
    @Query("SELECT * FROM polls WHERE message_id = :messageId")
    abstract fun observeByMessage(messageId: Ulid): Flow<PollWithOptionsAndVotes?>

    /** Live percentage bars. */
    @Query(
        """
        SELECT o.option_index AS option_index, o.text AS text, COUNT(v.voter_user_id) AS votes
        FROM poll_options o LEFT JOIN poll_votes v ON v.poll_id = o.poll_id AND v.option_index = o.option_index
        WHERE o.poll_id = :pollId
        GROUP BY o.option_index ORDER BY o.option_index
        """,
    )
    abstract fun observeTally(pollId: Ulid): Flow<List<PollOptionTally>>

    @Query("SELECT * FROM poll_votes WHERE poll_id = :pollId AND voter_user_id = :voter")
    protected abstract suspend fun votesOf(pollId: Ulid, voter: String): List<PollVoteEntity>

    @Query("DELETE FROM poll_votes WHERE poll_id = :pollId AND voter_user_id = :voter")
    protected abstract suspend fun deleteVotesOf(pollId: Ulid, voter: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertVotes(votes: List<PollVoteEntity>)

    @Query("UPDATE poll_votes SET is_pending = 0 WHERE poll_id = :pollId AND voter_user_id = :voter")
    abstract suspend fun markVoteSent(pollId: Ulid, voter: String): Int

    /**
     * Replaces [voter]'s ballot with [optionIndices] (empty = retract), last-writer-wins by HLC. Rejected (returns
     * `false`) for closed polls, stale ballots, unknown options, or several choices in a single-choice poll.
     */
    @Transaction
    open suspend fun castVote(
        pollId: Ulid,
        voter: String,
        optionIndices: Set<Int>,
        at: Instant,
        hlc: Long,
        pending: Boolean,
    ): Boolean {
        val poll = get(pollId) ?: return false
        if (poll.closedAt != null) return false
        if (!poll.isMultipleChoice && optionIndices.size > 1) return false
        if (votesOf(pollId, voter).any { it.hlc >= hlc }) return false
        if (optionIndices.any { it < 0 || it >= optionCount(pollId) }) return false
        deleteVotesOf(pollId, voter)
        insertVotes(optionIndices.map { PollVoteEntity(pollId, it, voter, at, pending, hlc) })
        return true
    }

    @Query("SELECT COUNT(*) FROM poll_options WHERE poll_id = :pollId")
    protected abstract suspend fun optionCount(pollId: Ulid): Int

    @Query("UPDATE polls SET closed_at = :at WHERE id = :id AND closed_at IS NULL")
    abstract suspend fun close(id: Ulid, at: Instant): Int
}
