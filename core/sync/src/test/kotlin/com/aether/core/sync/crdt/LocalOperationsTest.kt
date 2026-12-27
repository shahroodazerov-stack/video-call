package com.aether.core.sync.crdt

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.PassThroughSealer
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalOperationsTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private val hlc = HybridLogicalClock(clock)
    private val outbox = OutboxProcessor(
        TestTransactions(db), db.outboxDao(), db.messageDao(), hlc, PassThroughSealer(),
        { _, _ -> error("not sending in this test") }, clock, SingleAetherDispatchers(Dispatchers.Unconfined),
    )
    private val local = LocalOperations(
        TestTransactions(db), hlc, outbox, db.messageDao(), db.reactionDao(), db.pinDao(),
    ) { Fixtures.SELF }

    @After
    fun tearDown() = db.close()

    @Test
    fun localOperationsApplyImmediatelyAndQueueWithTheSameStamp(): Unit = runBlocking {
        val chat = fx.seedChat(db)
        val message = fx.outgoing(chat.id, "hello")
        outbox.enqueueMessage(message, listOf(Fixtures.PEER), ByteArray(0))
        val id = message.message.id
        db.messageDao().advanceDeliveryStatus(id, MessageStatus.SENT)

        assertTrue(local.react(chat.id, id, "👍", listOf(Fixtures.PEER)))
        assertTrue(local.edit(chat.id, id, "hello!", listOf(Fixtures.PEER)))
        assertEquals("hello!", db.messageDao().get(id)!!.body)

        val rows = db.outboxDao().observeForChat(chat.id).first()
        assertEquals(listOf(OutboxKind.MESSAGE, OutboxKind.REACTION, OutboxKind.EDIT), rows.map { it.kind })
        val reactionRow = rows[1]
        val envelope = OutboxPayload.decode(reactionRow.payload.toByteArray()) as OutboxPayload.Envelope
        assertEquals(reactionRow.id, envelope.envelopeId)
        assertEquals(HybridLogicalClock.of(reactionRow.id), db.reactionDao().reactionsOf(id, Fixtures.SELF).single().hlc)
        assertEquals(HybridLogicalClock.of(rows[2].id), db.messageDao().get(id)!!.hlc)

        assertTrue(local.revoke(chat.id, id, listOf(Fixtures.PEER)))
        assertFalse(local.edit(chat.id, id, "after revoke", listOf(Fixtures.PEER)))
        assertTrue(local.pin(chat.id, id).isEmpty())
        assertTrue(local.unpin(chat.id, id))
    }
}
