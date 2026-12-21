package com.aether.core.webrtc.history

import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallQualitySummary
import com.aether.core.webrtc.session.EndedCall
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.time.Instant
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CallHistoryTest {
    private val quality = CallQualitySummary(24, null, 80, 1.5f, 4.2f, 1_000, 2_000, relayed = true)

    private fun ended(reason: CallEndReason, connected: Long?, peer: ByteArray = byteArrayOf(0x0a, 0x1b)) = EndedCall(
        callId = "c0ffee",
        peer = CallPeer(peer, "Alex"),
        direction = CallDirectionKind.INCOMING,
        video = true,
        reason = reason,
        startedAtMillis = 1_000,
        connectedAtMillis = connected,
        endedAtMillis = 61_000,
        quality = quality,
    )

    private fun kotlinx.coroutines.test.TestScope.repository(dao: CallLogDao, chats: ChatDao) =
        CallHistoryRepository(dao, chats, UlidGenerator(FakeClock()), Lazy { error("unused") }, StandardTestDispatcher(testScheduler))

    @Test
    fun `end reasons map to history outcomes`() {
        assertEquals(CallOutcome.ANSWERED, CallHistoryRepository.outcomeOf(CallEndReason.HANGUP_REMOTE, connected = true))
        assertEquals(CallOutcome.MISSED, CallHistoryRepository.outcomeOf(CallEndReason.MISSED, connected = false))
        assertEquals(CallOutcome.CANCELLED, CallHistoryRepository.outcomeOf(CallEndReason.NO_ANSWER, connected = false))
        assertEquals(CallOutcome.FAILED, CallHistoryRepository.outcomeOf(CallEndReason.FAILED, connected = false))
        assertEquals(CallOutcome.BUSY, CallHistoryRepository.outcomeOf(CallEndReason.BUSY, connected = false))
        assertEquals(CallQualityGrade.EXCELLENT, CallQualityGrade.of(4.2f))
        assertEquals(CallQualityGrade.POOR, CallQualityGrade.of(2.0f))
        assertNull(CallQualityGrade.of(null))
    }

    @Test
    fun `missed call is logged unread with peer, chat and quality`() = runTest {
        val dao = mockk<CallLogDao>(relaxed = true)
        val chats = mockk<ChatDao>()
        coEvery { dao.findByCallId("c0ffee") } returns null
        coEvery { chats.findDirectChat("0a1b") } returns null
        val saved = slot<CallLogEntity>()
        coEvery { dao.upsert(capture(saved)) } returns Unit
        val repo = repository(dao, chats)

        repo.record(ended(CallEndReason.MISSED, connected = null))
        val row = saved.captured
        assertEquals(CallOutcome.MISSED, row.outcome)
        assertFalse(row.isRead)
        assertEquals("0a1b", row.peerUserId)
        assertEquals(CallDirection.INCOMING, row.direction)
        assertEquals(CallType.VIDEO, row.type)
        assertEquals(4.2f, row.qualityScore)
        assertEquals(true, row.wasRelayed)
    }

    @Test
    fun `an existing row for the call id is finished instead of duplicated`() = runTest {
        val dao = mockk<CallLogDao>(relaxed = true)
        val existing = mockk<CallLogEntity>()
        val id = UlidGenerator(FakeClock()).next()
        coEvery { existing.id } returns id
        coEvery { existing.endedAt } returns null
        coEvery { dao.findByCallId("c0ffee") } returns existing
        coEvery { dao.finish(any(), any(), any(), any(), any()) } returns true
        val repo = repository(dao, mockk())
        repo.record(ended(CallEndReason.HANGUP_LOCAL, connected = 2_000))
        coVerify { dao.finish(id, CallOutcome.ANSWERED, any(), any(), any()) }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test
    fun `account ids are logged in the same ULID form as users and chats`() = runTest {
        val account = UlidGenerator(FakeClock()).next()
        val chat = UlidGenerator(FakeClock(5)).next()
        val dao = mockk<CallLogDao>(relaxed = true)
        val chats = mockk<ChatDao>()
        coEvery { dao.findByCallId("c0ffee") } returns null
        coEvery { chats.findDirectChat(account.toString()) } returns mockk { coEvery { id } returns chat }
        val saved = slot<CallLogEntity>()
        coEvery { dao.upsert(capture(saved)) } returns Unit

        repository(dao, chats).record(ended(CallEndReason.HANGUP_REMOTE, connected = 2_000, peer = account.toBytes()))
        assertEquals(account.toString(), saved.captured.peerUserId)
        assertEquals(chat, saved.captured.chatId)
    }

    @Test
    fun `legacy hex peer ids are rewritten to the ULID form`() = runTest {
        val account = UlidGenerator(FakeClock()).next()
        val hex = account.toBytes().joinToString("") { "%02x".format(it) }
        val dao = mockk<CallLogDao>(relaxed = true)
        val chats = mockk<ChatDao>()
        coEvery { dao.legacyHexPeers() } returns listOf(hex)
        coEvery { chats.findDirectChat(account.toString()) } returns null
        repository(dao, chats).repairLegacyPeers()
        coVerify { dao.rewritePeer(hex, account.toString(), null) }
    }

    @Test
    fun `a late missed notice leaves a finished call alone`() = runTest {
        val dao = mockk<CallLogDao>(relaxed = true)
        val existing = mockk<CallLogEntity>()
        coEvery { existing.endedAt } returns Instant.ofEpochMilli(5)
        coEvery { dao.findByCallId("c0ffee") } returns existing
        repository(dao, mockk()).record(ended(CallEndReason.MISSED, connected = null))
        coVerify(exactly = 0) { dao.finish(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }
}
