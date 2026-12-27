package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.AetherDatabase
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.disappearingTimer
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.crdt.CrdtOperationApplier
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * End-to-end convergence of the chat power features between two replicas: everything the sender's repository queues
 * is replayed (as decrypted `Content`) into a second database through the real inbound appliers. Covers reaction
 * tombstones (gap G6), pins with an HLC on the wire (gap G5), quizzes, checklists, view-once and silent flags.
 */
@RunWith(RobolectricTestRunner::class)
class ChatSyncTest {
    private val sender = ChatHarness()
    private val receiver: AetherDatabase = inMemoryDatabase(sender.clock)
    private lateinit var chat: ChatEntity
    private val delivered = mutableSetOf<Ulid>()

    @After
    fun tearDown() {
        sender.close()
        receiver.close()
    }

    private fun seed() = runBlocking {
        chat = sender.fx.seedChat(sender.db)
        receiver.userDao().upsertAll(listOf(sender.fx.user(Fixtures.SELF), sender.fx.user(Fixtures.PEER)))
    }

    private fun applier() = ContentApplier(
        receiver.chatDao(),
        receiver.userDao(),
        receiver.messageDao(),
        CrdtOperationApplier(
            receiver.messageDao(), receiver.reactionDao(), receiver.pollDao(), receiver.checklistDao(),
            HybridLogicalClock(sender.clock), receiver.pinDao(), receiver.chatDao(), receiver.groupDao(),
        ),
        polls = receiver.pollDao(),
    )

    private fun opened(row: OutboxEntity): Opened.Decrypted {
        val payload = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope
        return Opened.Decrypted(
            encryptedMessage {
                id = row.id.toByteString()
                serverTs = sender.clock.nowMillis()
                flags = payload.flags
            },
            Fixtures.SELF,
            1,
            Content.parseFrom(payload.content),
        )
    }

    /** Delivers every not-yet-delivered outbox row, in queue order; returns what was delivered. */
    private suspend fun deliverNew(): List<OutboxEntity> {
        val rows = sender.db.outboxDao().observeForChat(chat.id).first().filter { it.id !in delivered }
        val applier = applier()
        rows.forEach { row ->
            TestTransactions(receiver).invoke { applier.apply(opened(row), Instant.ofEpochMilli(sender.clock.nowMillis())) }
            delivered += row.id
            // What the relay's receipt does: the sender now knows the message has left.
            if (row.kind == OutboxKind.MESSAGE) sender.db.messageDao().advanceDeliveryStatus(row.id, MessageStatus.SENT)
        }
        return rows
    }

    private suspend fun redeliver(row: OutboxEntity) {
        TestTransactions(receiver).invoke { applier().apply(opened(row), Instant.ofEpochMilli(sender.clock.nowMillis())) }
    }

    private suspend fun receiverChatId(): Ulid = receiver.chatDao().findDirectChat(Fixtures.SELF)!!.id

    @Test
    fun theDisappearingTimerIsSharedWithThePeerAndALateOlderChangeLoses(): Unit = runBlocking {
        seed()
        sender.messages.send(chat.id, OutgoingContent.Text("hello"))
        deliverNew()
        sender.chats.setDisappearingTimer(chat.id, 3_600L)
        val first = deliverNew().single()
        assertEquals(OutboxKind.DISAPPEARING_TIMER, first.kind)
        assertEquals(3_600L, receiver.chatDao().get(receiverChatId())!!.disappearingTimerSeconds)

        sender.clock.advanceBy(1_000)
        sender.chats.setDisappearingTimer(chat.id, null)
        deliverNew()
        assertNull(receiver.chatDao().get(receiverChatId())!!.disappearingTimerSeconds)
        // A redelivered (older) change does not bring the timer back.
        redeliver(first)
        assertNull(receiver.chatDao().get(receiverChatId())!!.disappearingTimerSeconds)
        assertNull(sender.db.chatDao().get(chat.id)!!.disappearingTimerSeconds)

        // Both sides got one notice per applied change (none for the losing redelivery); they never count as unread.
        val theirs = notices(receiver.messageDao(), receiverChatId())
        assertEquals(listOf<Long?>(3_600L, null), theirs.map { it.systemValue })
        assertTrue(theirs.none { it.isOutgoing })
        assertTrue(theirs.all { it.systemEvent == SystemEvent.DISAPPEARING_TIMER && it.senderUserId == Fixtures.SELF })
        assertEquals(1, receiver.chatDao().get(receiverChatId())!!.unreadCount)
        val ours = notices(sender.db.messageDao(), chat.id)
        assertEquals(listOf<Long?>(3_600L, null), ours.map { it.systemValue })
        assertTrue(ours.all { it.isOutgoing })
    }

    private suspend fun notices(dao: MessageDao, chatId: Ulid): List<MessageEntity> =
        dao.observeLatest(chatId, limit = 50).first().map { it.message }.filter { it.type == MessageType.SYSTEM }.sortedBy { it.timestamp }

    @Test
    fun aTimerOutsideTheOfferedValuesIsIgnored(): Unit = runBlocking {
        seed()
        sender.messages.send(chat.id, OutgoingContent.Text("hello"))
        deliverNew()
        val forged = sender.outbox.newOperation(
            OutboxKind.DISAPPEARING_TIMER,
            chat.id,
            null,
            listOf(Fixtures.PEER),
            content { disappearingTimer = disappearingTimer { seconds = 42 } }.toByteArray(),
        )
        redeliver(forged)
        assertNull(receiver.chatDao().get(receiverChatId())!!.disappearingTimerSeconds)
    }

    @Test
    fun reactionRemovalSyncsAsATombstoneThatSurvivesALateAdd(): Unit = runBlocking {
        seed()
        val id = sender.messages.send(chat.id, OutgoingContent.Text("react to me")).messageId
        deliverNew()
        sender.messages.react(chat.id, id, "🔥", remove = false)
        val add = deliverNew().single()
        assertEquals(listOf("🔥"), receiver.reactionDao().observeForMessage(id).first().map { it.emoji })

        sender.clock.advanceBy(1_000)
        sender.messages.react(chat.id, id, "🔥", remove = true)
        val removal = deliverNew().single()
        assertEquals(OutboxKind.REACTION, removal.kind)
        assertTrue(receiver.reactionDao().observeForMessage(id).first().isEmpty())
        assertNotNull(receiver.reactionDao().tombstoneOf(id, Fixtures.SELF))

        redeliver(add)
        assertTrue("a replayed older add must not resurrect the reaction", receiver.reactionDao().observeForMessage(id).first().isEmpty())
        assertTrue(sender.db.reactionDao().observeForMessage(id).first().isEmpty())
    }

    @Test
    fun pinsTravelWithTheirHlcAndUnpinTombstonesWin(): Unit = runBlocking {
        seed()
        val id = sender.messages.send(chat.id, OutgoingContent.Text("pin me")).messageId
        deliverNew()
        sender.messages.pin(chat.id, id)
        val pin = deliverNew().single()
        assertEquals(OutboxKind.PIN, pin.kind)
        val wire = opened(pin).content.pin
        assertEquals(HybridLogicalClock.of(pin.id), wire.hlc)
        assertFalse(wire.unpin)
        assertEquals(listOf(id), receiver.pinDao().observePinned(receiverChatId()).first().map { it.message.id })

        sender.clock.advanceBy(1_000)
        sender.messages.unpin(chat.id, id)
        assertTrue(opened(deliverNew().single()).content.pin.unpin)
        assertTrue(receiver.pinDao().observePinned(receiverChatId()).first().isEmpty())

        redeliver(pin)
        assertTrue(receiver.pinDao().observePinned(receiverChatId()).first().isEmpty())
    }

    @Test
    fun pinningASixthMessageEvictsTheOldestOnBothSides(): Unit = runBlocking {
        seed()
        val ids = (1..6).map { sender.messages.send(chat.id, OutgoingContent.Text("m$it")).messageId }
        val evicted = ids.flatMap { id ->
            sender.clock.advanceBy(1_000)
            sender.messages.pin(chat.id, id)
        }
        assertEquals(listOf(ids.first()), evicted)
        deliverNew()
        val pinned = receiver.pinDao().observePinned(receiverChatId()).first().map { it.message.id }
        assertEquals(ids.drop(1).reversed(), pinned)
    }

    @Test
    fun quizDefinitionSyncsAndVotesAreOneShot(): Unit = runBlocking {
        seed()
        val quiz = OutgoingContent.Poll("2+2?", listOf("3", "4", "5"), correctOptionIndex = 1, explanation = "basic maths")
        val messageId = sender.messages.send(chat.id, quiz).messageId
        deliverNew()
        val poll = receiver.messageDao().getWithRelations(messageId)!!.poll!!
        assertEquals(MessageType.POLL, receiver.messageDao().get(messageId)!!.type)
        assertTrue(poll.poll.isQuiz)
        assertEquals(1, poll.poll.correctOptionIndex)
        assertEquals("basic maths", poll.poll.explanation)
        assertEquals(listOf("3", "4", "5"), poll.orderedOptions.map { it.text })

        val pollId = poll.poll.id
        assertTrue(sender.messages.vote(chat.id, pollId, setOf(1)))
        sender.clock.advanceBy(1_000)
        assertFalse("quiz answers are final", sender.messages.vote(chat.id, pollId, setOf(2)))
        deliverNew()
        val tally = receiver.messageDao().getWithRelations(messageId)!!.poll!!.tally
        assertEquals(1, tally[1])
        assertEquals(1, tally.values.sum())
    }

    @Test
    fun multipleChoicePollVotesAreWholeBallotLww(): Unit = runBlocking {
        seed()
        val messageId = sender.messages.send(
            chat.id,
            OutgoingContent.Poll("Lunch?", listOf("Pizza", "Sushi", "Tacos"), multipleChoice = true),
        )
            .messageId
        deliverNew()
        val pollId = receiver.messageDao().getWithRelations(messageId)!!.poll!!.poll.id
        sender.messages.vote(chat.id, pollId, setOf(0, 2))
        sender.clock.advanceBy(1_000)
        sender.messages.vote(chat.id, pollId, setOf(1))
        deliverNew()
        assertEquals(setOf(1), receiver.messageDao().getWithRelations(messageId)!!.poll!!.choicesOf(Fixtures.SELF))
    }

    @Test
    fun checklistArrivesAsAChecklistAndConcurrentEditsConverge(): Unit = runBlocking {
        seed()
        val id = sender.messages.send(chat.id, OutgoingContent.Checklist("Trip", listOf("Passport", "Charger"))).messageId
        deliverNew()
        val received = receiver.messageDao().getWithRelations(id)!!
        assertEquals(MessageType.CHECKLIST, received.message.type)
        assertEquals("Trip", received.message.body)
        assertEquals(listOf("Passport", "Charger"), received.visibleChecklistItems.map { it.text })

        val items = sender.db.messageDao().getWithRelations(id)!!.visibleChecklistItems
        sender.messages.setChecklistItemChecked(chat.id, id, items[0].id, checked = true)
        val added = sender.messages.addChecklistItem(chat.id, id, "Sunscreen")
        sender.messages.removeChecklistItem(chat.id, id, items[1].id)
        val ops = deliverNew()
        assertTrue(ops.all { it.kind == OutboxKind.CHECKLIST_OP })

        // Replaying the ops in reverse order must not change the converged state.
        ops.reversed().forEach { redeliver(it) }
        val converged = receiver.messageDao().getWithRelations(id)!!.visibleChecklistItems
        assertEquals(listOf("Passport", "Sunscreen"), converged.map { it.text })
        assertTrue(converged.first { it.text == "Passport" }.isChecked)
        assertEquals(added, converged.first { it.text == "Sunscreen" }.id)
    }

    @Test
    fun viewOnceSilentAndForwardFlagsAreAppliedOnReceipt(): Unit = runBlocking {
        seed()
        val secret = sender.messages.send(chat.id, OutgoingContent.Text("once"), SendOptions(viewOnce = true, silent = true)).messageId
        deliverNew()
        val stored = receiver.messageDao().get(secret)!!
        assertTrue(stored.isViewOnce)
        assertTrue(stored.isSilent)
        assertFalse(stored.isOutgoing)
    }

    @Test
    fun editsAndRevokesConvergeOnTheReceiver(): Unit = runBlocking {
        seed()
        val id = sender.messages.send(chat.id, OutgoingContent.Text("draft")).messageId
        deliverNew()
        sender.clock.advanceBy(1_000)
        sender.messages.edit(chat.id, id, "final")
        deliverNew()
        assertEquals("final", receiver.messageDao().get(id)!!.body)
        assertEquals(listOf("draft"), receiver.messageDao().observeEditHistory(id).first().map { it.previousBody })

        sender.messages.revoke(chat.id, id)
        deliverNew()
        assertTrue(receiver.messageDao().get(id)!!.isRevoked)
    }
}
