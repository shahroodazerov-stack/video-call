package com.aether.core.sync.crdt

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.relation.MessageBundle
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.ChecklistOp
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.checklistOp
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.edit
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.proto.wire.pollVote
import com.aether.core.proto.wire.reaction
import com.aether.core.proto.wire.revoke
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.time.Instant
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
class CrdtConvergenceTest {
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val replicas = List(2) { inMemoryDatabase(clock) }
    private val authorA = HybridLogicalClock(clock)
    private val authorB = HybridLogicalClock(clock)
    private val target = fx.ulids.next()
    private val checklistMessage = fx.ulids.next()
    private val pollId = fx.ulids.next()

    @After
    fun tearDown() = replicas.forEach { it.close() }

    private fun applier(db: AetherDatabase) = ContentApplier(
        db.chatDao(),
        db.userDao(),
        db.messageDao(),
        CrdtOperationApplier(db.messageDao(), db.reactionDao(), db.pollDao(), db.checklistDao(), HybridLogicalClock(clock)),
    )

    private suspend fun seed(db: AetherDatabase) {
        val chat = fx.seedChat(db)
        // Both people's operations belong to this one chat, which a group id names on the wire.
        chats[db] = chat.id
        fun msg(id: Ulid, type: MessageType) = MessageEntity(
            id = id, chatId = chat.id, senderUserId = Fixtures.PEER, isOutgoing = false, type = type,
            body = "original", status = MessageStatus.RECEIVED, timestamp = fx.now(), hlc = HybridLogicalClock.of(id),
        )
        listOf(target to MessageType.TEXT, checklistMessage to MessageType.CHECKLIST, pollId to MessageType.POLL).forEach { (id, type) ->
            db.messageDao().insertIncoming(MessageBundle(msg(id, type)), countAsUnread = false, mentionsSelf = false)
        }
        val poll = PollEntity(id = pollId, messageId = pollId, question = "q", isMultipleChoice = true, createdAt = fx.now())
        db.pollDao().create(poll, List(3) { "o$it" })
    }

    private fun op(id: Ulid, sender: String, body: Content) = Opened.Decrypted(
        encryptedMessage {
            this.id = id.toByteString()
            serverTs = clock.nowMillis()
        },
        sender,
        1,
        body,
    )

    private val chats = HashMap<AetherDatabase, Ulid>()

    private fun Opened.Decrypted.inChat(db: AetherDatabase) =
        Opened.Decrypted(envelope.toBuilder().setGroupId(chats.getValue(db).toByteString()).build(), senderUser, senderDevice, content)

    private suspend fun applyAll(db: AetherDatabase, ops: List<Opened.Decrypted>) {
        val applier = applier(db)
        // One op per transaction: arrival order matters only if the CRDT is wrong.
        ops.forEach { item -> TestTransactions(db).invoke { applier.apply(item.inChat(db), Instant.now()) } }
    }

    private fun editOf(newText: String, on: Ulid = target) = content {
        edit = edit {
            targetId = on.toByteString()
            text = newText
        }
    }

    private fun reactionOf(symbol: String, on: Ulid = target) = content {
        reaction = reaction {
            targetId = on.toByteString()
            emoji = symbol
        }
    }

    private fun checklistOf(kind: ChecklistOp.Op, label: String) = content {
        checklist = checklistOp {
            checklistId = checklistMessage.toByteString()
            op = kind
            itemId = 1
            text = label
        }
    }

    private fun voteOf(vararg options: Int) = content {
        pollVote = pollVote {
            this.pollId = this@CrdtConvergenceTest.pollId.toByteString()
            optionIndexes += options.toList()
        }
    }

    private fun scenario(): List<Opened.Decrypted> {
        val editA = authorA.nextOperationId()
        clock.advanceBy(1)
        val editB = authorB.nextOperationId()
        val react1 = authorA.nextOperationId()
        clock.advanceBy(1)
        val react2 = authorA.nextOperationId()
        val check = authorA.nextOperationId()
        val rename = authorB.nextOperationId()
        val add = authorA.idFor(HybridLogicalClock.of(check) - 10)
        val vote1 = authorA.nextOperationId()
        val vote2 = authorA.nextOperationId()
        val strangerEdit = authorB.nextOperationId()
        return listOf(
            op(editA, Fixtures.PEER, editOf("edit A")),
            op(editB, Fixtures.PEER, editOf("edit B")),
            op(react1, Fixtures.SELF, reactionOf("👍")),
            op(react2, Fixtures.SELF, reactionOf("🔥")),
            op(add, Fixtures.PEER, checklistOf(ChecklistOp.Op.ADD_ITEM, "milk")),
            op(check, Fixtures.SELF, checklistOf(ChecklistOp.Op.CHECK, "")),
            op(rename, Fixtures.PEER, checklistOf(ChecklistOp.Op.RENAME_ITEM, "oat milk")),
            op(vote1, Fixtures.SELF, voteOf(0)),
            op(vote2, Fixtures.SELF, voteOf(1, 2)),
            op(strangerEdit, Fixtures.SELF, editOf("hijack")),
        )
    }

    private data class State(
        val body: String?,
        val reactions: List<String>,
        val item: Triple<String, Boolean, String?>?,
        val votes: List<Int>,
    )

    private suspend fun state(db: AetherDatabase): State {
        val item = db.checklistDao().get(CrdtOperationApplier.itemUlid(checklistMessage, 1))
        return State(
            db.messageDao().get(target)?.body,
            db.reactionDao().reactionsOf(target, Fixtures.SELF).map { it.emoji },
            item?.let { Triple(it.text, it.isChecked, it.checkedBy) },
            db.pollDao().observeTally(pollId).first().filter { it.votes > 0 }.map { it.optionIndex }.sorted(),
        )
    }

    @Test
    fun replicasConvergeRegardlessOfArrivalOrder(): Unit = runBlocking {
        replicas.forEach { seed(it) }
        val ops = scenario()
        applyAll(replicas[0], ops)
        applyAll(replicas[1], ops.reversed())
        val a = state(replicas[0])
        val b = state(replicas[1])
        assertEquals(a, b)
        assertEquals("edit B", a.body)
        assertEquals(listOf("🔥"), a.reactions)
        assertEquals(Triple("oat milk", true, Fixtures.SELF), a.item)
        assertEquals(listOf(1, 2), a.votes)
    }

    @Test
    fun revokeIsTerminalAndBatchOrderingPutsMessagesBeforeOperations(): Unit = runBlocking {
        val db = replicas[0]
        seed(db)
        val revokeId = authorA.nextOperationId()
        clock.advanceBy(5)
        val laterEdit = authorA.nextOperationId()
        val applier = applier(db)
        TestTransactions(db).invoke {
            val revocation = op(revokeId, Fixtures.PEER, content { revoke = revoke { targetId = target.toByteString() } })
            applier.apply(revocation.inChat(db), Instant.now())
        }
        val edited = TestTransactions(db).invoke {
            applier.apply(op(laterEdit, Fixtures.PEER, editOf("zombie")).inChat(db), Instant.now())
        }
        assertFalse(edited)
        assertTrue(db.messageDao().get(target)!!.isRevoked)

        val newMessage = fx.ulids.next()
        val reactToNew = authorA.nextOperationId()
        val batch = listOf(
            op(reactToNew, Fixtures.SELF, reactionOf("❤", newMessage)),
            op(newMessage, Fixtures.PEER, content { text = "hi" }),
        )
        val ordered = applier.order(batch)
        assertEquals(newMessage.toByteString(), ordered.first().envelope.id)
        TestTransactions(db).invoke { ordered.forEach { applier.apply(it.inChat(db), Instant.now()) } }
        assertEquals(listOf("❤"), db.reactionDao().reactionsOf(newMessage, Fixtures.SELF).map { it.emoji })
    }
}
