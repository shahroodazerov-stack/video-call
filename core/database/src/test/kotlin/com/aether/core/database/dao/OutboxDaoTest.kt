package com.aether.core.database.dao

import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.OutboxState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OutboxDaoTest {
    private val data = TestData()
    private val db = TestDatabases.inMemory(data.clock)
    private val outbox = db.outboxDao()
    private val chat = data.chat()

    @After
    fun tearDown() = db.close()

    @Test
    fun bulkStartYieldsToEarlierOrUrgentWorkAcrossClaimsButNotFutureRetries() = runTest {
        db.chatDao().insert(chat)
        val row = data.outbox(chat.id)
        val now = row.createdAt
        val before = now.minusSeconds(1)
        outbox.enqueue(row)
        assertTrue(outbox.precedesUpload(OutboxKind.MESSAGE, now, now))
        assertFalse(outbox.precedesUpload(OutboxKind.MESSAGE, before, now))
        outbox.preferCheckIn(row.idempotencyKey, now)
        assertTrue(outbox.precedesUpload(OutboxKind.MESSAGE, before, now))
        outbox.claim(now, 1)
        assertTrue(outbox.precedesUpload(OutboxKind.MESSAGE, now, now))
        outbox.scheduleRetry(row.id, now.plusSeconds(10), "IO", now)
        assertFalse(outbox.precedesUpload(OutboxKind.MESSAGE, now, now))
        assertTrue(outbox.precedesUpload(OutboxKind.MESSAGE, now, now.plusSeconds(10)))
        outbox.acknowledge(listOf(row.id))
        assertFalse(outbox.precedesUpload(OutboxKind.MESSAGE, now, now.plusSeconds(10)))
    }

    @Test
    fun checkInSurvivesOneInterruptedClaimWithoutStarvingOlderText() = runTest {
        db.chatDao().insert(chat)
        val ordinary = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val urgent = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val now = data.now()
        outbox.enqueue(ordinary)
        outbox.enqueue(urgent)
        outbox.preferCheckIn(urgent.idempotencyKey, now)
        assertEquals(urgent.id, outbox.claim(now, 1).single().id)
        outbox.resetInFlight(now.plusSeconds(60))
        assertEquals(urgent.id, outbox.claim(now.plusSeconds(60), 1).single().id)
        outbox.scheduleRetry(urgent.id, now.plusSeconds(90), "TIMEOUT", now.plusSeconds(60))
        assertEquals(ordinary.id, outbox.ready(now.plusSeconds(90), 1).single().id)
    }

    @Test
    fun interruptedSecondAttemptGetsOneLastTurnAfterBackoff() = runTest {
        db.chatDao().insert(chat)
        val older = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val urgent = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val now = data.now()
        outbox.enqueue(older)
        outbox.enqueue(urgent)
        outbox.preferCheckIn(urgent.idempotencyKey, now)
        for ((index, error) in listOf("TIMEOUT", "IO", "IO").withIndex()) {
            val at = now.plusSeconds(index * 60L)
            assertEquals(urgent.id, outbox.claim(at, 1).single().id)
            outbox.scheduleRetry(urgent.id, at.plusSeconds(60), error, at)
            assertEquals(older.id, outbox.ready(at.plusSeconds(59), 1).single().id)
        }
        assertEquals(older.id, outbox.ready(now.plusSeconds(180), 1).single().id)
    }

    @Test
    fun checkInDoesNotBypassSignalBackoffOrSelectionAge() = runTest {
        db.chatDao().insert(chat)
        val ordinary = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val urgent = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val signal = data.outbox(null, OutboxPriority.P0_CALL_SIGNALING, OutboxKind.CALL_SIGNAL)
        val now = data.now()
        listOf(ordinary, urgent, signal).forEach { outbox.enqueue(it) }
        outbox.preferCheckIn(urgent.idempotencyKey, now)
        assertEquals(listOf(signal.id, urgent.id), outbox.claim(now, 2).map { it.id })
        outbox.scheduleRetry(urgent.id, now.plusSeconds(10), "IO", now)
        assertEquals(ordinary.id, outbox.ready(now, 1).single().id)
        assertEquals(urgent.id, outbox.ready(now.plusSeconds(10), 1).single().id)
        assertEquals(ordinary.id, outbox.ready(now.plusSeconds(3600), 1).single().id)
        outbox.preferCheckIn(urgent.idempotencyKey, now.plusSeconds(7200))
        assertEquals(ordinary.id, outbox.ready(now.plusSeconds(3600), 1).single().id)
    }

    @Test
    fun drainsByLaneThenUlidAndClaimsAtomically() = runTest {
        db.chatDao().insert(chat)
        val media = data.outbox(chat.id, OutboxPriority.P3_MEDIA_AND_BACKUP)
        val text1 = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        val signal = data.outbox(null, OutboxPriority.P0_CALL_SIGNALING, OutboxKind.CALL_SIGNAL)
        val text2 = data.outbox(chat.id, OutboxPriority.P1_TEXT_MESSAGES)
        listOf(media, text1, signal, text2).forEach { outbox.enqueue(it) }

        val claimed = outbox.claim(data.now(), limit = 3)

        assertEquals(listOf(signal.id, text1.id, text2.id), claimed.map { it.id })
        assertTrue(claimed.all { it.state == OutboxState.IN_FLIGHT && it.attempts == 1 })
        assertEquals(listOf(media.id), outbox.claim(data.now(), limit = 10).map { it.id })
        assertTrue(outbox.claim(data.now(), limit = 10).isEmpty())
        assertEquals(4, outbox.observePendingCount().first())
    }

    @Test
    fun retriesBackOffAndAcksDelete() = runTest {
        db.chatDao().insert(chat)
        val entry = data.outbox(chat.id)
        outbox.enqueue(entry)
        outbox.claim(data.now(), 10)
        outbox.scheduleRetry(entry.id, data.now().plusSeconds(30), "TIMEOUT", data.now())

        assertTrue(outbox.claim(data.now(), 10).isEmpty())
        assertEquals(data.now().plusSeconds(30), outbox.nextAttemptAt())
        data.clock.advanceBy(30_000)
        assertEquals(2, outbox.claim(data.now(), 10).single().attempts)

        outbox.acknowledge(listOf(entry.id))
        assertEquals(0, outbox.observePendingCount().first())
    }

    @Test
    fun crashRecoveryRequeuesInFlightAndExpediteSkipsBackoff() = runTest {
        db.chatDao().insert(chat)
        val a = data.outbox(chat.id)
        val b = data.outbox(chat.id)
        outbox.enqueue(a)
        outbox.enqueue(b)
        outbox.claim(data.now(), 1)
        outbox.scheduleRetry(b.id, data.now().plusSeconds(600), null, data.now())

        assertEquals(1, outbox.resetInFlight(data.now()))
        assertEquals(1, outbox.expediteAll(data.now()))
        assertEquals(setOf(a.id, b.id), outbox.claim(data.now(), 10).map { it.id }.toSet())
    }

    @Test
    fun idempotencyKeysAreUniqueAndPermanentFailuresNeedManualRetry() = runTest {
        db.chatDao().insert(chat)
        val entry = data.outbox(chat.id)
        assertTrue(outbox.enqueueIfAbsent(entry))
        assertFalse(outbox.enqueueIfAbsent(entry.copy(id = data.ulid())))

        outbox.markPermanentFailure(entry.id, "REJECTED", data.now())
        assertTrue(outbox.claim(data.now(), 10).isEmpty())
        assertEquals(1, outbox.retryNow(entry.id, data.now()))
        assertEquals(listOf(entry.id), outbox.claim(data.now(), 10).map { it.id })
    }

    @Test
    fun deletingTheChatDropsItsQueuedOperations() = runTest {
        db.chatDao().insert(chat)
        outbox.enqueue(data.outbox(chat.id))
        outbox.enqueue(data.outbox(null, OutboxPriority.P2_RECEIPTS_AND_PRESENCE, OutboxKind.SELF_SYNC))
        db.chatDao().delete(chat.id)
        assertEquals(1, outbox.observePendingCount().first())
    }
}
