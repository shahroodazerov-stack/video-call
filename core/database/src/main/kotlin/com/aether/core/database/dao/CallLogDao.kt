package com.aether.core.database.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.database.relation.CallQuality
import java.time.Instant
import kotlinx.coroutines.flow.Flow

@Dao
interface CallLogDao {
    @Upsert
    suspend fun upsert(call: CallLogEntity)

    @Query("SELECT * FROM call_logs WHERE call_id = :callId")
    suspend fun findByCallId(callId: String): CallLogEntity?

    @Transaction
    @Query("SELECT * FROM call_logs ORDER BY started_at DESC")
    fun pagingSource(): PagingSource<Int, CallLogWithPeer>

    /** "Missed" filter of the Call History hub. */
    @Transaction
    @Query("SELECT * FROM call_logs WHERE outcome IN (2, 7) ORDER BY started_at DESC")
    fun missedPagingSource(): PagingSource<Int, CallLogWithPeer>

    @Transaction
    @Query("SELECT * FROM call_logs WHERE chat_id = :chatId ORDER BY started_at DESC LIMIT :limit")
    fun observeForChat(chatId: Ulid, limit: Int): Flow<List<CallLogWithPeer>>

    @Query("SELECT COUNT(*) FROM call_logs WHERE outcome = 2 AND is_read = 0")
    fun observeUnreadMissedCount(): Flow<Int>

    @Query("UPDATE call_logs SET is_read = 1 WHERE is_read = 0")
    suspend fun markAllRead(): Int

    @Query("SELECT * FROM call_logs WHERE id = :id")
    suspend fun get(id: Ulid): CallLogEntity?

    /** Records how a call ended together with its quality summary; returns `false` for an unknown call. */
    @Transaction
    suspend fun finish(id: Ulid, outcome: CallOutcome, connectedAt: Instant?, endedAt: Instant, quality: CallQuality): Boolean {
        val call = get(id) ?: return false
        upsert(
            call.copy(
                outcome = outcome,
                connectedAt = call.connectedAt ?: connectedAt,
                endedAt = endedAt,
                avgAudioBitrateKbps = quality.avgAudioBitrateKbps,
                avgVideoBitrateKbps = quality.avgVideoBitrateKbps,
                avgRttMs = quality.avgRttMs,
                packetLossPercent = quality.packetLossPercent,
                qualityScore = quality.qualityScore,
                bytesSent = quality.bytesSent,
                bytesReceived = quality.bytesReceived,
                wasRelayed = quality.wasRelayed,
            ),
        )
        return true
    }

    @Query("DELETE FROM call_logs WHERE id IN (:ids)")
    suspend fun delete(ids: List<Ulid>): Int

    /** Peer ids written in the legacy hex form (32 characters) before call logs used ULID strings. */
    @Query("SELECT DISTINCT peer_user_id FROM call_logs WHERE length(peer_user_id) = 32")
    suspend fun legacyHexPeers(): List<String>

    @Query("UPDATE call_logs SET peer_user_id = :peer, chat_id = COALESCE(chat_id, :chatId) WHERE peer_user_id = :legacy")
    suspend fun rewritePeer(legacy: String, peer: String, chatId: Ulid?): Int

    @Query("DELETE FROM call_logs WHERE started_at < :before")
    suspend fun deleteOlderThan(before: Instant): Int
}
