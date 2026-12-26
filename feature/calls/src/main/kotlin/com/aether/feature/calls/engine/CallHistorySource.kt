package com.aether.feature.calls.engine

import androidx.paging.PagingSource
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.webrtc.history.CallHistoryRepository
import com.aether.core.webrtc.notification.MissedCallNotifier
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow

/** Call History hub data of Phase 159 (Room-backed); production is [RepositoryCallHistorySource]. */
interface CallHistorySource {
    fun all(): PagingSource<Int, CallLogWithPeer>
    fun missed(): PagingSource<Int, CallLogWithPeer>
    fun unreadMissedCount(): Flow<Int>
    suspend fun markAllRead(): Int
    suspend fun delete(entries: List<CallLogEntity>): Int

    /** 1-tap call-back; false when the row has no peer to call (e.g. a group call). */
    fun callBack(entry: CallLogEntity): Boolean
}

class RepositoryCallHistorySource @Inject constructor(
    private val repository: CallHistoryRepository,
    private val missedCalls: MissedCallNotifier,
) : CallHistorySource {
    override fun all(): PagingSource<Int, CallLogWithPeer> = repository.all()
    override fun missed(): PagingSource<Int, CallLogWithPeer> = repository.missed()
    override fun unreadMissedCount(): Flow<Int> = repository.unreadMissedCount()
    override suspend fun markAllRead(): Int {
        // Seen in the list, so they no longer need their notifications either.
        missedCalls.clearAll()
        return repository.markAllRead()
    }
    override suspend fun delete(entries: List<CallLogEntity>): Int = repository.delete(entries)
    override fun callBack(entry: CallLogEntity): Boolean = repository.callBack(entry) != null
}
