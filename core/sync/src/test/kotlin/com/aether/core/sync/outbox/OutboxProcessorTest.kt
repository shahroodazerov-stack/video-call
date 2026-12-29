package com.aether.core.sync.outbox

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.UntrustedIdentityException
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.OutboxState
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerError
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.serverError
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import com.google.protobuf.ByteString
import java.io.IOException
import java.time.Instant
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Seals by wrapping the plaintext `Content` unchanged (no crypto) for one recipient device. */
class PassThroughSealer(
    private val missing: () -> List<DeviceAddress> = { emptyList() },
    private val untrusted: () -> Set<String> = { emptySet() },
) : OutboundEnvelopeSealer {
    override suspend fun seal(payload: OutboxPayload.Envelope): SealResult {
        if (payload.recipients.any { it in untrusted() }) throw UntrustedIdentityException("identity not trusted for sending")
        val absent = missing()
        if (absent.isNotEmpty()) return SealResult.MissingSessions(absent)
        return SealResult.Sealed(
            payload.recipients.map { user ->
                encryptedMessage {
                    id = payload.envelopeId.toByteString()
                    recipient = Ulid.parse(user).toByteString()
                    recipientDevice = 1
                    ciphertext = ByteString.copyFrom(payload.content)
                }
            },
        )
    }
}

@RunWith(RobolectricTestRunner::class)
class OutboxProcessorTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private val sent = mutableListOf<ClientFrame>()
    private var respond: (ClientFrame) -> ServerFrame = { frame ->
        serverFrame {
            receipt = serverReceipt {
                messageId = frame.send.id
                serverTs = 1_234L
            }
        }
    }
    private var missing: List<DeviceAddress> = emptyList()
    private var untrusted: Set<String> = emptySet()

    private var scarcePath = false
    private var segmented = false
    private val processor = OutboxProcessor(
        transaction = TestTransactions(db),
        outbox = db.outboxDao(),
        messages = db.messageDao(),
        hlc = HybridLogicalClock(clock),
        sealer = PassThroughSealer({ missing }, { untrusted }),
        transport = { _, frame ->
            synchronized(sent) { sent += frame }
            respond(frame)
        },
        clock = clock,
        dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
        receiptDelayMillis = { 5_000L },
        scarce = { scarcePath },
        segmentedRelay = { segmented },
        random = Random(1),
    )

    @After
    fun tearDown() = db.close()

    private fun newChat() = runBlocking { fx.seedChat(db) }

    @Test
    fun messageIsPersistedBeforeSendingAndAcknowledgedOnce() = runBlocking {
        val chat = newChat()
        val bundle = fx.outgoing(chat.id, "hello")
        processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "hello".toByteArray())

        assertEquals(MessageStatus.QUEUED, db.messageDao().get(bundle.message.id)!!.status)
        assertEquals(1, db.outboxDao().observePendingCount().first())
        assertTrue(sent.isEmpty())

        assertEquals(1, processor.drain())
        assertEquals(1, sent.size)
        assertEquals(bundle.message.id.toByteString(), sent.single().send.id)
        val stored = db.messageDao().get(bundle.message.id)!!
        assertEquals(MessageStatus.SENT, stored.status)
        assertEquals(Instant.ofEpochMilli(1_234L), stored.serverTimestamp)
        assertEquals(0, db.outboxDao().observePendingCount().first())
        assertEquals(0, processor.drain())
        assertEquals(1, sent.size)
    }

    @Test
    fun backlogIsSealedAsOneBurstInUlidOrder() = runBlocking {
        val chat = newChat()
        val ids = (1..20).map { n ->
            val bundle = fx.outgoing(chat.id, "m$n")
            processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "m$n".toByteArray())
            bundle.message.id
        }
        assertEquals(20, processor.drain())
        val burst = sent.single().send
        assertEquals(EnvelopeBurst.burstId(ids).toByteString(), burst.id)
        val items = EnvelopeBurst.decode(burst.ciphertext.toByteArray())
        assertEquals(ids, items.map { it.id })
        assertEquals((1..20).map { "m$it" }, items.map { it.content.decodeToString() })
        ids.forEach { assertEquals(MessageStatus.SENT, db.messageDao().get(it)!!.status) }
    }

    @Test
    fun scarceBurstsKeepUrgentSeparateAndRespectContentAndCountLimits() = runBlocking {
        val chat = newChat()
        scarcePath = true
        val ids = listOf(10, 10, 10, 10, 300, 300, 12).map { size ->
            val bundle = fx.outgoing(chat.id, "queued")
            processor.enqueueMessage(bundle, listOf(Fixtures.PEER), ByteArray(size) { 1 })
            bundle.message.id
        }
        db.outboxDao().preferCheckIn("msg:${ids.last()}", Instant.ofEpochMilli(clock.nowMillis()))
        assertEquals(7, processor.drain())
        assertEquals(4, sent.size)
        assertEquals(ids.last().toByteString(), sent.first().send.id)
        val grouped = sent[1].send
        assertEquals(EnvelopeBurst.burstId(ids.take(4)).toByteString(), grouped.id)
        assertEquals(ids.take(4), EnvelopeBurst.decode(grouped.ciphertext.toByteArray()).map { it.id })
        assertEquals(ids[4].toByteString(), sent[2].send.id)
        assertEquals(ids[5].toByteString(), sent[3].send.id)
    }

    @Test
    fun directStreamAmortizesReadyBacklogAfterUrgentAndPreservesMemberOrder() = runBlocking {
        val chat = newChat()
        scarcePath = true
        segmented = true
        val ids = List(35) {
            val message = fx.outgoing(chat.id, "queued")
            processor.enqueueMessage(message, listOf(Fixtures.PEER), ByteArray(16) { 1 })
            message.message.id
        }
        db.outboxDao().preferCheckIn("msg:${ids.last()}", Instant.ofEpochMilli(clock.nowMillis()))
        assertEquals(ids.size, processor.drain())
        assertEquals(3, sent.size)
        assertEquals(ids.last().toByteString(), sent.first().send.id)
        val batches = sent.drop(1).map { EnvelopeBurst.decode(it.send.ciphertext.toByteArray()).map { item -> item.id } }
        assertEquals(listOf(32, 2), batches.map { it.size })
        assertEquals(ids.dropLast(1), batches.flatten())
    }

    @Test
    fun burstsSplitOnRecipientChange() = runBlocking {
        val chat = newChat()
        val recipients = listOf(Fixtures.PEER, Fixtures.PEER, Fixtures.SELF, Fixtures.PEER)
        val ids = recipients.mapIndexed { n, to ->
            val bundle = fx.outgoing(chat.id, "m$n")
            processor.enqueueMessage(bundle, listOf(to), "m$n".toByteArray())
            bundle.message.id
        }
        processor.drain()
        assertEquals(3, sent.size)
        assertEquals(ids.take(2), EnvelopeBurst.decode(sent[0].send.ciphertext.toByteArray()).map { it.id })
        assertEquals(listOf(ids[2], ids[3]).map { it.toByteString() }, sent.drop(1).map { it.send.id })
    }

    @Test
    fun urgentClaimIsIsolatedEvenBeforeTheFirstRateSample() = runBlocking {
        val chat = newChat()
        val ids = List(7) { index ->
            val bundle = fx.outgoing(chat.id, "queued $index")
            processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "queued $index".toByteArray())
            bundle.message.id
        }
        db.outboxDao().preferCheckIn("msg:${ids.last()}", Instant.ofEpochMilli(clock.nowMillis()))
        assertEquals(ids.size, processor.drain())
        assertEquals(2, sent.size)
        assertEquals(ids.last().toByteString(), sent.first().send.id)
        val items = EnvelopeBurst.decode(sent.last().send.ciphertext.toByteArray())
        assertEquals(ids.dropLast(1), items.map { it.id })
    }

    @Test
    fun scarceBurstRetriesRetainTheOrderedMemberIds() = runBlocking {
        val chat = newChat()
        scarcePath = true
        val ids = List(4) { index ->
            val bundle = fx.outgoing(chat.id, "retry $index")
            processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "retry $index".toByteArray())
            bundle.message.id
        }
        val ok = respond
        respond = { throw IOException("lost reply") }
        assertEquals(0, processor.drain())
        respond = ok
        clock.advanceBy(10_000)
        assertEquals(4, processor.drain())
        assertEquals(2, sent.size)
        for (frame in sent) {
            assertEquals(EnvelopeBurst.burstId(ids).toByteString(), frame.send.id)
            assertEquals(ids, EnvelopeBurst.decode(frame.send.ciphertext.toByteArray()).map { it.id })
        }
    }

    @Test
    fun transientFailureRetriesWithTheSameEnvelopeId() = runBlocking {
        val chat = newChat()
        val bundle = fx.outgoing(chat.id, "retry me")
        var failures = 1
        val ok = respond
        respond = { frame -> if (failures-- > 0) throw IOException("link dropped") else ok(frame) }
        processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "x".toByteArray())

        assertEquals(0, processor.drain())
        val row = db.outboxDao().observeForChat(chat.id).first().single()
        assertEquals(OutboxState.FAILED_RETRYABLE, row.state)
        assertEquals(OutboxErrors.IO, row.lastErrorCode)

        clock.advanceBy(10_000)
        assertEquals(1, processor.drain())
        assertEquals(2, sent.size)
        assertEquals(sent[0].send.id, sent[1].send.id)
        assertEquals(MessageStatus.SENT, db.messageDao().get(bundle.message.id)!!.status)
    }

    @Test
    fun rateLimitHonoursRetryAfterAndPermanentErrorsFailTheBubble() = runBlocking {
        val chat = newChat()
        respond = { serverFrame { error = serverError { code = ServerError.Code.RATE_LIMITED; retryAfterMs = 42_000 } } }
        val limited = fx.outgoing(chat.id, "a")
        processor.enqueueMessage(limited, listOf(Fixtures.PEER), "a".toByteArray())
        processor.drain()
        assertEquals(Instant.ofEpochMilli(clock.nowMillis() + 42_000), db.outboxDao().nextAttemptAt())

        respond = { serverFrame { error = serverError { code = ServerError.Code.UNKNOWN_RECIPIENT } } }
        clock.advanceBy(42_000)
        processor.drain()
        assertEquals(MessageStatus.FAILED, db.messageDao().get(limited.message.id)!!.status)
        assertEquals(OutboxState.FAILED_PERMANENT, db.outboxDao().observeForChat(chat.id).first().single().state)
        assertNull(db.outboxDao().nextAttemptAt())
    }

    @Test
    fun aDeviceTheRelayNoLongerKnowsIsForgottenAndTheRestGoesOut() = runBlocking {
        val chat = newChat()
        val gone = mutableListOf<DeviceAddress>()
        val accept = respond
        val processor = OutboxProcessor(
            transaction = TestTransactions(db),
            outbox = db.outboxDao(),
            messages = db.messageDao(),
            hlc = HybridLogicalClock(clock),
            sealer = PassThroughSealer(),
            transport = { _, frame ->
                if (gone.isEmpty()) serverFrame { error = serverError { code = ServerError.Code.UNKNOWN_RECIPIENT } } else accept(frame)
            },
            clock = clock,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
            onDeviceGone = { gone += it },
        )
        val bundle = fx.outgoing(chat.id, "hi")
        processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "hi".toByteArray())
        processor.drain()
        assertEquals(listOf(DeviceAddress(Fixtures.PEER, 1)), gone)
        assertEquals(MessageStatus.SENT, db.messageDao().get(bundle.message.id)!!.status)
    }

    @Test
    fun aFullRecipientMailboxDefersOnlyThatMessageForTheServerHint() = runBlocking {
        val chat = newChat()
        val accept = respond
        respond = { serverFrame { error = serverError { code = ServerError.Code.MAILBOX_FULL; retryAfterMs = 60_000 } } }
        val waiting = fx.outgoing(chat.id, "later")
        processor.enqueueMessage(waiting, listOf(Fixtures.PEER), "later".toByteArray())
        processor.drain()
        assertEquals(Instant.ofEpochMilli(clock.nowMillis() + 60_000), db.outboxDao().nextAttemptAt())
        assertEquals("MAILBOX_FULL", db.outboxDao().observeForChat(chat.id).first().single().lastErrorCode)
        assertNotEquals(MessageStatus.FAILED, db.messageDao().get(waiting.message.id)!!.status)

        respond = accept
        clock.advanceBy(60_000)
        assertEquals(1, processor.drain())
        assertEquals(MessageStatus.SENT, db.messageDao().get(waiting.message.id)!!.status)
    }

    @Test
    fun missingSessionsAreRequestedAndTheRowWaits() = runBlocking {
        val chat = newChat()
        missing = listOf(DeviceAddress(Fixtures.PEER, 2))
        processor.enqueueMessage(fx.outgoing(chat.id, "x"), listOf(Fixtures.PEER), "x".toByteArray())
        val needed = async(Dispatchers.Unconfined) { processor.sessionsNeeded.first() }
        processor.drain()
        assertEquals(listOf(DeviceAddress(Fixtures.PEER, 2)), needed.await())
        assertEquals(OutboxErrors.NO_SESSION, db.outboxDao().observeForChat(chat.id).first().single().lastErrorCode)
        assertTrue(sent.isEmpty())

        missing = emptyList()
        clock.advanceBy(10_000)
        assertEquals(1, processor.drain())
    }

    @Test
    fun aRecipientsUnapprovedKeyHoldsOnlyTheirMessages() = runBlocking {
        val chat = newChat()
        untrusted = setOf(Fixtures.PEER)
        val held = fx.outgoing(chat.id, "to the reinstalled peer")
        processor.enqueueMessage(held, listOf(Fixtures.PEER), "held".toByteArray())
        val other = fx.outgoing(chat.id, "to someone else")
        processor.enqueueMessage(other, listOf(Fixtures.SELF), "other".toByteArray())

        assertEquals("the pass goes on past the held row", 1, processor.drain())
        val row = db.outboxDao().observeForChat(chat.id).first().single()
        assertEquals(OutboxErrors.UNTRUSTED_IDENTITY, row.lastErrorCode)
        assertNotEquals(MessageStatus.FAILED, db.messageDao().get(held.message.id)!!.status)
        assertEquals(MessageStatus.SENT, db.messageDao().get(other.message.id)!!.status)

        untrusted = emptySet()
        processor.expedite()
        assertEquals(1, processor.drain())
        assertEquals(MessageStatus.SENT, db.messageDao().get(held.message.id)!!.status)
    }

    @Test
    fun operationsAreIdempotentAndReceiptsWaitForTheBatchWindow() = runBlocking {
        val chat = newChat()
        val reaction = processor.newOperation(OutboxKind.REACTION, chat.id, null, listOf(Fixtures.PEER), byteArrayOf(1))
        assertTrue(processor.enqueue(reaction))
        assertTrue(!processor.enqueue(reaction.copy(id = fx.ulids.next())))

        respond = { serverFrame { } }
        val ids = List(3) { fx.ulids.next() }
        processor.enqueueReceipt(AckBatch.Kind.READ, chat.id, Ulid.parse(Fixtures.PEER), ids + ids.first())
        processor.drain()
        assertEquals(listOf(ClientFrame.BodyCase.SEND), sent.map { it.bodyCase })

        clock.advanceBy(5_000)
        processor.drain()
        val ack = sent.last().ack
        assertEquals(AckBatch.Kind.READ, ack.kind)
        assertEquals(ids.sorted(), WireIds.unpackIds(ack.messageIds))
        assertEquals(0, db.outboxDao().observePendingCount().first())
    }

    @Test
    fun scarceReceiptMergeKeepsKindsAndRoutesSeparateAndRetriesEveryMember() = runBlocking {
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        val ids = List(3) { fx.ulids.next() }.sorted()
        scarcePath = true
        processor.enqueueReceipt(AckBatch.Kind.DELIVERED, chat, sender, ids.take(2))
        processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, ids.take(1))
        processor.enqueueReceipt(AckBatch.Kind.DELIVERED, chat, fx.ulids.next(), ids.take(1))
        processor.enqueueReceipt(AckBatch.Kind.DELIVERED, chat, sender, ids.drop(1))
        respond = { throw IOException("lost reply") }
        processor.drain()
        assertEquals(4, db.outboxDao().observePendingCount().first())
        assertEquals(3, sent.size)
        assertEquals(AckBatch.Kind.DELIVERED, sent.first().ack.kind)
        assertEquals(ids, WireIds.unpackIds(sent.first().ack.messageIds))
        clock.advanceBy(600_000)
        respond = { serverFrame { } }
        assertEquals(4, processor.drain())
        assertEquals(6, sent.size)
        assertEquals(0, db.outboxDao().observePendingCount().first())
    }

    @Test
    fun scarceDeliveryCanPassAFreshReadButCannotStarveAnOlderOne() = runBlocking {
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        scarcePath = true
        respond = { serverFrame { } }
        for (age in listOf(0L, 300_000L)) {
            processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, listOf(fx.ulids.next()))
            clock.advanceBy(age)
            processor.enqueueReceipt(AckBatch.Kind.DELIVERED, chat, sender, listOf(fx.ulids.next()))
            assertEquals(2, processor.drain())
        }
        val delivery = AckBatch.Kind.DELIVERED
        val read = AckBatch.Kind.READ
        assertEquals(listOf(delivery, read, read, delivery), sent.map { it.ack.kind })
    }

    @Test
    fun queuedReadBatchesDistinguishInteriorIdsAndPeer() = runBlocking {
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        val ids = List(4) { fx.ulids.next() }.sorted()
        val first = ids - ids[1]
        val second = ids - ids[2]
        suspend fun queue(peer: Ulid, batch: List<Ulid>) =
            processor.enqueueReceipt(AckBatch.Kind.READ, chat, peer, batch)
        assertTrue(queue(sender, first))
        assertTrue(queue(sender, second))
        assertTrue(queue(fx.ulids.next(), first))
        assertTrue(!queue(sender, first.reversed()))
        assertEquals(3, db.outboxDao().observePendingCount().first())
    }

    @Test
    fun healthyReaderDoesNotRepeatAcceptedReadToASlowPeer() = runBlocking {
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        val ids = List(2) { fx.ulids.next() }
        respond = { serverFrame { } }
        for (batch in listOf(ids.take(1), ids)) {
            assertTrue(processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, batch))
            clock.advanceBy(5_000)
            processor.drain()
        }
        assertEquals(2, sent.size)
        assertEquals(ids.drop(1), WireIds.unpackIds(sent.last().ack.messageIds))
    }

    @Test
    fun skipOnlyPreviouslyAcceptedReadsOnTheSameScarceRoute() = runBlocking {
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        val other = fx.ulids.next()
        val first = fx.ulids.next()
        val next = fx.ulids.next()
        scarcePath = true
        respond = { serverFrame { } }
        suspend fun submit(kind: AckBatch.Kind, peer: Ulid, ids: List<Ulid>): Boolean {
            val queued = processor.enqueueReceipt(kind, chat, peer, ids)
            processor.drain()
            return queued
        }
        assertTrue(submit(AckBatch.Kind.READ, sender, listOf(first)))
        assertTrue(submit(AckBatch.Kind.READ, sender, listOf(first, next)))
        assertEquals(listOf(next), WireIds.unpackIds(sent.last().ack.messageIds))
        assertTrue(!submit(AckBatch.Kind.READ, sender, listOf(first)))
        assertTrue(submit(AckBatch.Kind.DELIVERED, sender, listOf(first)))
        assertTrue(submit(AckBatch.Kind.READ, other, listOf(first)))
        clock.advanceBy(300_001)
        assertTrue(submit(AckBatch.Kind.READ, sender, listOf(first)))
        assertEquals(5, sent.size)
    }

    @Test
    fun repeatedOverlappingReadsStayBoundedEvenInAnActiveConversation() = runBlocking {
        scarcePath = true
        val chat = newChat().id
        val sender = Ulid.parse(Fixtures.PEER)
        val ids = listOf(fx.ulids.next())
        respond = { serverFrame { } }
        assertTrue(processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, ids))
        assertEquals(1, processor.drain())
        assertEquals(1, sent.size)
        repeat(17) {
            clock.advanceBy(200_000)
            assertTrue(!processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, ids))
        }
        clock.advanceBy(200_000)
        assertTrue(processor.enqueueReceipt(AckBatch.Kind.READ, chat, sender, ids))
    }

    @Test
    fun inFlightRowsFromACrashedProcessAreResent() = runBlocking {
        val chat = newChat()
        val entry = processor.newOperation(OutboxKind.EDIT, chat.id, null, listOf(Fixtures.PEER), byteArrayOf(2))
        processor.enqueue(entry)
        db.outboxDao().claim(fx.now(), 10)
        assertEquals(0, processor.drain())

        val job = processor.start(this)
        kotlinx.coroutines.withTimeout(5_000) { db.outboxDao().observePendingCount().first { it == 0 } }
        job.cancel()
        assertEquals(1, sent.size)
        assertEquals(OutboxPriority.P1_TEXT_MESSAGES, entry.priority)
    }

    @Test
    fun aDeviceTheContactJustLinkedGetsTheMessageToo() = runBlocking {
        val processor = OutboxProcessor(
            transaction = TestTransactions(db),
            outbox = db.outboxDao(),
            messages = db.messageDao(),
            hlc = HybridLogicalClock(clock),
            sealer = { payload ->
                SealResult.Sealed(
                    listOf(
                        encryptedMessage {
                            id = payload.envelopeId.toByteString()
                            recipient = Ulid.parse(payload.recipients.single()).toByteString()
                            recipientDevice = maxOf(1, payload.onlyDevice)
                            ciphertext = ByteString.copyFrom(payload.content)
                        },
                    ),
                )
            },
            transport = { _, frame ->
                sent += frame
                serverFrame {
                    receipt = serverReceipt {
                        messageId = frame.send.id
                        recipientDevices = 2
                    }
                }
            },
            clock = clock,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
            discoverDevices = { user, count -> if (count > 1) listOf(DeviceAddress(user, 2)) else emptyList() },
        )
        val bundle = fx.outgoing(newChat().id, "hello")
        processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "hello".toByteArray())
        processor.drain()

        assertEquals(listOf(1, 2), sent.map { it.send.recipientDevice })
        val item = EnvelopeBurst.decode(sent.last().send.ciphertext.toByteArray()).single()
        assertEquals(bundle.message.id, item.id)
        assertEquals("hello", item.content.decodeToString())
        assertEquals(0, processor.drain())
    }

    /** Found with two phones: a background flush replaced half way left the reply "sending" until the next app start. */
    @Test
    fun receiptCanLeaveWhileScarceTextWaitsForItsAck() = runBlocking {
        val sending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val acknowledged = CompletableDeferred<Unit>()
        val queue = OutboxProcessor(
            transaction = TestTransactions(db),
            outbox = db.outboxDao(),
            messages = db.messageDao(),
            hlc = HybridLogicalClock(clock),
            sealer = PassThroughSealer(),
            transport = { _, frame ->
                if (frame.hasAck()) {
                    acknowledged.complete(Unit)
                    serverFrame { }
                } else {
                    sending.complete(Unit)
                    release.await()
                    respond(frame)
                }
            },
            clock = clock,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
            config = OutboxConfig(batchSize = 1),
            scarce = { true },
        )
        val chat = newChat()
        val message = fx.outgoing(chat.id, "outgoing")
        queue.enqueueMessage(message, listOf(Fixtures.PEER), "outgoing".toByteArray())
        val flush = async(Dispatchers.Default) { queue.drain() }
        withTimeout(5_000) { sending.await() }
        // Fully occupy the next page of normal claims before a receipt becomes ready.
        val next = fx.outgoing(chat.id, "another")
        queue.enqueueMessage(next, listOf(Fixtures.PEER), "another".toByteArray())
        queue.enqueueReceipt(AckBatch.Kind.READ, chat.id, Ulid.parse(Fixtures.PEER), listOf(fx.ulids.next()))
        withTimeout(5_000) { acknowledged.await() }
        assertTrue(!flush.isCompleted)
        release.complete(Unit)
        assertEquals(3, flush.await())
        assertEquals(0, db.outboxDao().observePendingCount().first())
    }

    @Test
    fun deliveryAndTextCanLeaveWhileScarceReadWaitsForItsAck() = runBlocking {
        val sending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val acknowledged = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        val queue = OutboxProcessor(
            transaction = TestTransactions(db),
            outbox = db.outboxDao(),
            messages = db.messageDao(),
            hlc = HybridLogicalClock(clock),
            sealer = PassThroughSealer(),
            transport = { _, frame ->
                if (!frame.hasAck()) {
                    acknowledged.complete(Unit)
                    respond(frame)
                } else if (frame.ack.kind == AckBatch.Kind.DELIVERED) {
                    delivered.complete(Unit)
                    serverFrame { }
                } else {
                    sending.complete(Unit)
                    release.await()
                    serverFrame { }
                }
            },
            clock = clock,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
            config = OutboxConfig(batchSize = 1),
            scarce = { true },
        )
        val chat = newChat()
        queue.enqueueReceipt(AckBatch.Kind.READ, chat.id, Ulid.parse(Fixtures.PEER), listOf(fx.ulids.next()))
        val flush = async(Dispatchers.Default) { queue.drain() }
        withTimeout(5_000) { sending.await() }
        queue.enqueueReceipt(AckBatch.Kind.DELIVERED, chat.id, Ulid.parse(Fixtures.PEER), listOf(fx.ulids.next()))
        withTimeout(5_000) { delivered.await() }
        val next = fx.outgoing(chat.id, "another")
        queue.enqueueMessage(next, listOf(Fixtures.PEER), "another".toByteArray())
        withTimeout(5_000) { acknowledged.await() }
        assertTrue(!flush.isCompleted)
        release.complete(Unit)
        assertEquals(3, flush.await())
        assertEquals(0, db.outboxDao().observePendingCount().first())
    }

    @Test
    fun aFlushStoppedHalfWayLeavesItsMessageForTheNextPass() = runBlocking {
        val sending = CompletableDeferred<Unit>()
        var stuck = true
        val processor = OutboxProcessor(
            transaction = TestTransactions(db),
            outbox = db.outboxDao(),
            messages = db.messageDao(),
            hlc = HybridLogicalClock(clock),
            sealer = PassThroughSealer(),
            transport = { _, frame ->
                if (stuck) {
                    sending.complete(Unit)
                    awaitCancellation()
                }
                respond(frame)
            },
            clock = clock,
            dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined),
        )
        val bundle = fx.outgoing(newChat().id, "welcome back")
        processor.enqueueMessage(bundle, listOf(Fixtures.PEER), "welcome back".toByteArray())

        val flush = launch(Dispatchers.Default) { processor.drain() }
        withTimeout(5_000) { sending.await() }
        flush.cancelAndJoin()
        stuck = false

        assertEquals(1, processor.drain())
        assertEquals(MessageStatus.SENT, db.messageDao().get(bundle.message.id)!!.status)
    }
}
