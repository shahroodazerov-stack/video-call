package com.aether.core.webrtc.history

import androidx.paging.PagingSource
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.hexToBytes
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.toHex
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.database.relation.CallQuality
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallLifecycleListener
import com.aether.core.webrtc.session.CallManager
import com.aether.core.webrtc.session.CallQualitySummary
import com.aether.core.webrtc.session.EndedCall
import dagger.Lazy
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** "Excellent / Good / Fair / Poor" label of the call quality summary (MOS 1–5). */
enum class CallQualityGrade {
    EXCELLENT,
    GOOD,
    FAIR,
    POOR,
    ;

    companion object {
        fun of(mos: Float?): CallQualityGrade? = when {
            mos == null -> null
            mos >= EXCELLENT_MOS -> EXCELLENT
            mos >= GOOD_MOS -> GOOD
            mos >= FAIR_MOS -> FAIR
            else -> POOR
        }

        private const val EXCELLENT_MOS = 4.0f
        private const val GOOD_MOS = 3.6f
        private const val FAIR_MOS = 3.1f
    }
}

/**
 * Call History hub data (Phase 159). Writes one `call_logs` row per finished call (as a [CallLifecycleListener]),
 * de-duplicated by signaling call id, and exposes the paged lists, the missed-call badge and 1-tap call-back.
 * Peer rows are keyed by the account's ULID string, like users and chats (rows from older builds are rewritten once).
 */
@Singleton
class CallHistoryRepository internal constructor(
    private val dao: CallLogDao,
    private val chats: ChatDao,
    private val ids: UlidGenerator,
    private val calls: Lazy<CallManager>,
    io: CoroutineDispatcher,
) : CallLifecycleListener {
    @Inject
    constructor(
        dao: CallLogDao,
        chats: ChatDao,
        ids: UlidGenerator,
        calls: Lazy<CallManager>,
        dispatchers: AetherDispatchers,
    ) : this(dao, chats, ids, calls, dispatchers.io)

    private val scope = CoroutineScope(SupervisorJob() + io)

    init {
        scope.launch { repairLegacyPeers() }
    }

    /** Rewrites hex peer ids from older builds into the ULID form, linking those rows to the contact and the chat. */
    internal suspend fun repairLegacyPeers() {
        try {
            dao.legacyHexPeers().forEach { legacy ->
                val bytes = runCatching { legacy.hexToBytes() }.getOrNull() ?: return@forEach
                val peer = accountId(bytes)
                dao.rewritePeer(legacy, peer, chats.findDirectChat(peer)?.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "legacy call-log ids not rewritten" }
        }
    }

    override fun onCallEnded(call: EndedCall) {
        scope.launch { record(call) }
    }

    internal suspend fun record(call: EndedCall) {
        val outcome = outcomeOf(call.reason, call.connectedAtMillis != null)
        val quality = call.quality.toEntity()
        val endedAt = Instant.ofEpochMilli(call.endedAtMillis)
        val connectedAt = call.connectedAtMillis?.let(Instant::ofEpochMilli)
        val existing = dao.findByCallId(call.callId)
        if (existing != null) {
            // A late hangup for a call this device already finished (before a restart) does not make it a missed one.
            if (outcome == CallOutcome.MISSED && existing.endedAt != null) return
            dao.finish(existing.id, outcome, connectedAt, endedAt, quality)
            return
        }
        val peer = if (call.group) null else accountId(call.peer.userId)
        dao.upsert(
            CallLogEntity(
                id = ids.next(),
                callId = call.callId,
                chatId = peer?.let { chats.findDirectChat(it) }?.id,
                peerUserId = peer,
                direction = if (call.direction == CallDirectionKind.INCOMING) CallDirection.INCOMING else CallDirection.OUTGOING,
                type = when {
                    call.group -> if (call.video) CallType.GROUP_VIDEO else CallType.GROUP_VOICE
                    else -> if (call.video) CallType.VIDEO else CallType.VOICE
                },
                outcome = outcome,
                startedAt = Instant.ofEpochMilli(call.startedAtMillis),
                connectedAt = connectedAt,
                endedAt = endedAt,
                avgAudioBitrateKbps = quality.avgAudioBitrateKbps,
                avgVideoBitrateKbps = quality.avgVideoBitrateKbps,
                avgRttMs = quality.avgRttMs,
                packetLossPercent = quality.packetLossPercent,
                qualityScore = quality.qualityScore,
                bytesSent = quality.bytesSent,
                bytesReceived = quality.bytesReceived,
                wasRelayed = quality.wasRelayed,
                isRead = outcome != CallOutcome.MISSED,
            ),
        )
        SafeLogger.d(TAG) { "logged call ($outcome)" }
    }

    fun all(): PagingSource<Int, CallLogWithPeer> = dao.pagingSource()

    fun missed(): PagingSource<Int, CallLogWithPeer> = dao.missedPagingSource()

    fun unreadMissedCount(): Flow<Int> = dao.observeUnreadMissedCount()

    suspend fun markAllRead(): Int = dao.markAllRead()

    suspend fun delete(entries: List<CallLogEntity>): Int = dao.delete(entries.map { it.id })

    /** 1-tap call-back from a history row. */
    fun callBack(entry: CallLogEntity): Job? {
        val peer = entry.peerUserId ?: return null
        val bytes = Ulid.parseOrNull(peer)?.toBytes() ?: runCatching { peer.hexToBytes() }.getOrNull() ?: return null
        return calls.get().startCall(bytes, video = entry.type == CallType.VIDEO)
    }

    companion object {
        private const val TAG = "CallHistory"
        private const val ULID_BYTES = 16

        /**
         * Account ids are stored as ULID strings everywhere else (users, chats), so the log uses the same form: that is
         * what links a row to the contact's name and to the 1:1 chat. Other lengths fall back to hex.
         */
        fun accountId(userId: ByteArray): String =
            if (userId.size == ULID_BYTES) Ulid.fromBytes(userId).toString() else userId.toHex()

        fun outcomeOf(reason: CallEndReason, connected: Boolean): CallOutcome = when (reason) {
            CallEndReason.HANGUP_LOCAL, CallEndReason.HANGUP_REMOTE -> if (connected) CallOutcome.ANSWERED else CallOutcome.FAILED
            CallEndReason.MISSED -> CallOutcome.MISSED
            CallEndReason.DECLINED -> CallOutcome.DECLINED
            CallEndReason.BUSY -> CallOutcome.BUSY
            CallEndReason.NO_ANSWER, CallEndReason.CANCELLED -> CallOutcome.CANCELLED
            CallEndReason.FAILED -> if (connected) CallOutcome.ANSWERED else CallOutcome.FAILED
            // Picked up on another of our devices: that device logs the call; this one records it as answered.
            CallEndReason.ANSWERED_ELSEWHERE, CallEndReason.MOVED -> CallOutcome.ANSWERED
        }

        fun CallQualitySummary.toEntity() = CallQuality(
            avgAudioBitrateKbps = avgAudioBitrateKbps,
            avgVideoBitrateKbps = avgVideoBitrateKbps,
            avgRttMs = avgRttMs,
            packetLossPercent = packetLossPercent,
            qualityScore = mos,
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            wasRelayed = relayed,
        )
    }
}
