package com.aether.core.sync.receipts

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ackBatch
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.reaction
import com.aether.core.proto.wire.serverFrame
import com.aether.core.sync.engine.InboundSource
import com.aether.core.sync.engine.PlaintextOpener
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.recovery.InboundFollowUps
import com.aether.core.sync.recovery.MissingMessages
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import com.google.protobuf.ByteString
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Ticks both ways: what this device tells senders, and what recipients' receipts do to our own messages. */
@RunWith(RobolectricTestRunner::class)
class ReceiptsTest {
    private val h = ChatHarness()
    private val messages: MessageDao = h.db.messageDao()
    private val acked = mutableListOf<ByteString>()
    private val processor = ReceiptProcessor(
        source = { Channel<ServerFrame>() },
        messages = messages,
        receipts = h.db.readReceiptDao(),
        chats = h.db.chatDao(),
        groups = h.db.groupDao(),
        selfUserId = { Fixtures.SELF },
        sharesReads = { h.privacy.settings.first().sendReadReceipts },
        transaction = h.transactions,
        acks = { acked += it },
        clock = h.clock,
        dispatchers = h.dispatchers,
    )
    private val queuedAtAck = mutableListOf<OutboxEntity>()
    private val engine = SyncEngine(
        source = object : InboundSource {
            override val deliveries = Channel<ServerFrame>()
            override val syncReplies = Channel<ServerFrame>()

            override suspend fun request(frame: ClientFrame): ServerFrame = error("unused")
        },
        opener = PlaintextOpener,
        applier = ContentApplier(h.db.chatDao(), h.db.userDao(), messages),
        syncState = h.db.syncStateDao(),
        transaction = h.transactions,
        // What is durable at the moment the relay may forget the messages.
        acks = { queuedAtAck += runBlocking { rows() } },
        clock = h.clock,
        dispatchers = h.dispatchers,
        followUps = InboundFollowUps(
            DeliveryReceipts(messages, h.outbox),
            MissingMessages(messages, h.db.chatDao(), h.db.groupDao(), h.db.userDao(), h.outbox, { Fixtures.SELF }, h.clock),
        ),
    )

    @After
    fun tearDown() = h.close()

    private suspend fun rows() = h.db.outboxDao().ready(h.fx.now().plusSeconds(3_600), 100)
        .filter { it.kind == OutboxKind.DELIVERY_RECEIPT || it.kind == OutboxKind.READ_RECEIPT }

    private fun payload(row: OutboxEntity) = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Receipt

    private fun receipt(kind: AckBatch.Kind, from: String, id: Ulid, mailbox: Ulid = h.fx.ulids.next()) = serverFrame {
        mailboxId = mailbox.toByteString()
        ack = ackBatch {
            this.kind = kind
            messageIds = WireIds.packIds(listOf(id))
            senderUser = Ulid.parse(from).toByteString()
            ts = h.clock.nowMillis()
        }
    }

    private suspend fun sent(chatId: Ulid): Ulid {
        val bundle = h.fx.outgoing(chatId, "hi")
        messages.insertBundle(bundle)
        messages.setStatus(bundle.message.id, MessageStatus.SENT)
        return bundle.message.id
    }

    private suspend fun status(id: Ulid) = messages.get(id)?.status

    private suspend fun group(vararg members: String): Ulid {
        val id = h.fx.ulids.next()
        val at = h.fx.now()
        h.db.groupDao().create(
            ChatEntity(id = id, type = ChatType.GROUP, title = "Team", createdAt = at, updatedAt = at),
            GroupEntity(id = id, chatId = id, name = "Team", createdBy = Fixtures.SELF, createdAt = at, updatedAt = at),
            (members.toList() + Fixtures.SELF).map { GroupMemberEntity(id, it, GroupRole.MEMBER, MemberStatus.ACTIVE, joinedAt = at) },
        )
        return id
    }

    private fun incoming(text: String, id: Ulid = h.fx.ulids.next(), from: String = Fixtures.PEER) = serverFrame {
        deliver = encryptedMessage {
            this.id = id.toByteString()
            senderUser = Ulid.parse(from).toByteString()
            senderDevice = 1
            ciphertext = content { this.text = text }.toByteString()
        }
    }

    @Test
    fun ticksFollowTheRecipientAndNeverGoBack(): Unit = runBlocking {
        val id = sent(h.fx.seedChat(h.db).id)
        val mailbox = h.fx.ulids.next()
        processor.process(listOf(receipt(AckBatch.Kind.DELIVERED, Fixtures.PEER, id, mailbox = mailbox)))
        assertEquals(MessageStatus.DELIVERED, status(id))
        assertEquals("stored receipts are acknowledged by their mailbox id", listOf(mailbox.toByteString()), acked)

        processor.process(listOf(receipt(AckBatch.Kind.READ, Fixtures.PEER, id)))
        processor.process(listOf(receipt(AckBatch.Kind.DELIVERED, Fixtures.PEER, id)))
        assertEquals(MessageStatus.READ, status(id))
        assertNotNull(h.db.readReceiptDao().observeForMessage(id).first().single().readAt)
    }

    @Test
    fun aGroupMessageTurnsOnlyWhenEveryoneGotThatFar(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        val group = group(Fixtures.PEER, OTHER)
        val id = sent(group)
        processor.process(listOf(receipt(AckBatch.Kind.READ, Fixtures.PEER, id)))
        assertEquals("one of two members", MessageStatus.SENT, status(id))
        processor.process(listOf(receipt(AckBatch.Kind.DELIVERED, OTHER, id)))
        assertEquals(MessageStatus.DELIVERED, status(id))
        processor.process(listOf(receipt(AckBatch.Kind.READ, OTHER, id)))
        assertEquals(MessageStatus.READ, status(id))
    }

    @Test
    fun receiptsFromAnyoneElseChangeNothing(): Unit = runBlocking {
        val id = sent(h.fx.seedChat(h.db).id)
        processor.process(
            listOf(
                receipt(AckBatch.Kind.READ, OTHER, id),
                receipt(AckBatch.Kind.READ, Fixtures.SELF, id),
                receipt(AckBatch.Kind.READ, Fixtures.PEER, h.fx.ulids.next()),
                serverFrame { ack = ackBatch { kind = AckBatch.Kind.READ; messageIds = ByteString.copyFromUtf8("odd") } },
            ),
        )
        assertEquals(MessageStatus.SENT, status(id))
        assertTrue(h.db.readReceiptDao().observeForMessage(id).first().isEmpty())
        assertEquals("all stored ones are still acknowledged", 3, acked.size)
    }

    @Test
    fun hidingOwnReadsHidesTheirs(): Unit = runBlocking {
        val id = sent(h.fx.seedChat(h.db).id)
        h.privacyPreferences.setRule(PrivacySetting.ReadReceipts, AudienceRule.Nobody)
        processor.process(listOf(receipt(AckBatch.Kind.READ, Fixtures.PEER, id)))
        assertEquals(MessageStatus.DELIVERED, status(id))
        assertNull(h.db.readReceiptDao().observeForMessage(id).first().single().readAt)
    }

    @Test
    fun arrivedMessagesAreConfirmedToTheirSenderBeforeTheRelayForgetsThem(): Unit = runBlocking {
        val first = h.fx.ulids.next()
        val second = h.fx.ulids.next()
        val reaction = serverFrame {
            deliver = encryptedMessage {
                id = h.fx.ulids.next().toByteString()
                senderUser = Ulid.parse(Fixtures.PEER).toByteString()
                senderDevice = 1
                ciphertext = content { reaction = reaction { targetId = first.toByteString(); emoji = "+" } }.toByteString()
            }
        }
        engine.processBatch(listOf(incoming("a", first), incoming("b", second), reaction))
        val row = queuedAtAck.single()
        assertEquals(OutboxKind.DELIVERY_RECEIPT, row.kind)
        assertEquals(Ulid.parse(Fixtures.PEER), payload(row).senderUser)
        assertEquals("a reaction has no tick", listOf(first, second), payload(row).messageIds)
    }

    @Test
    fun aRedeliveredMessageIsConfirmedAgainAndABlockedSenderLearnsNothing(): Unit = runBlocking {
        val id = h.fx.ulids.next()
        engine.processBatch(listOf(incoming("a", id)))
        h.db.outboxDao().acknowledge(rows().map { it.id })
        engine.processBatch(listOf(incoming("a", id)))
        assertEquals("the first receipt may have died with the process", listOf(id), payload(rows().single()).messageIds)

        h.db.outboxDao().acknowledge(rows().map { it.id })
        h.db.userDao().upsert(h.fx.user(Fixtures.PEER).copy(isBlocked = true))
        engine.processBatch(listOf(incoming("b")))
        assertTrue(rows().isEmpty())
    }

    @Test
    fun jumpingToTheEndOfAChatReadsEverythingSkipped(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        val ids = List(30) { h.fx.ulids.next() }
        engine.processBatch(ids.map { incoming("m", it) })
        h.db.outboxDao().acknowledge(rows().map { it.id })
        val chat = h.db.chatDao().findDirectChat(Fixtures.PEER)!!
        h.chats.markRead(chat.id, ids.last(), mapOf(Fixtures.PEER to ids.takeLast(3)))
        assertEquals(ids.toSet(), rows().flatMap { payload(it).messageIds }.toSet())
    }

    private companion object {
        const val OTHER = "01HZZZZZZZZZZZZZZZZZZZZZZN"
    }
}
