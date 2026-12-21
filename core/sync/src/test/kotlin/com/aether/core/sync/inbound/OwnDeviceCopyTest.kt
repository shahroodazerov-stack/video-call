package com.aether.core.sync.inbound

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.DisappearingTimer
import com.aether.core.proto.wire.Edit
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.crdt.CrdtOperationApplier
import com.aether.core.sync.groups.Device
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.groups.testCompressor
import com.aether.core.sync.outbox.EnvelopeBurst
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.aether.core.sync.outbox.SessionEnvelopeSealer
import com.aether.core.sync.testing.TestTransactions
import com.google.protobuf.ByteString
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Copies of what an account sends reach its other devices (`OutboxPayload.Envelope.selfSync`). A 1:1 copy carries
 * `Content.sync_destination`, so the other device files it under the conversation with the peer, as sent: never
 * under a chat "with" the account itself, never unread.
 */
@RunWith(RobolectricTestRunner::class)
class OwnDeviceCopyTest {
    private val network = GroupNetwork()
    private val alice = network.device("alice")
    private val alice2 = network.device("alice", userId = alice.userId, deviceId = 2)
    private val bob = network.device("bob")
    private val sealer by lazy { SessionEnvelopeSealer(alice.sessions, alice.db.deviceDao(), alice.credentials, testCompressor) }
    private var next = 0

    private fun id(): Ulid = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5F" + "ABCDEFGHJK"[next / 10] + "0123456789"[next++ % 10])

    private fun text(t: String) = Content.newBuilder().setText(t).setSentAt(SENT_AT).build().toByteArray()

    private suspend fun seal(content: ByteArray, recipients: List<String>, envelopeId: Ulid = id()): List<EncryptedMessage> {
        val payload = OutboxPayload.Envelope(envelopeId = envelopeId, recipients = recipients, content = content)
        return (sealer.seal(payload) as SealResult.Sealed).envelopes
    }

    private fun List<EncryptedMessage>.copyFor(device: Device): EncryptedMessage = single {
        it.recipient.toUlidOrNull().toString() == device.userId && it.recipientDevice == device.address.deviceId
    }.toBuilder()
        .setSenderUser(ByteString.copyFrom(Ulid.parse(alice.userId).toBytes()))
        .setSenderDevice(alice.address.deviceId)
        .setServerTs(SENT_AT)
        .build()

    private suspend fun open(device: Device, envelope: EncryptedMessage): List<Opened.Decrypted> =
        when (val opened = SessionEnvelopeOpener(device.sessions, testCompressor).open(envelope)) {
            is Opened.Decrypted -> listOf(opened)
            is Opened.Burst -> opened.items
            is Opened.Failed -> error("not opened: ${opened.reason}")
        }

    private suspend fun applyOn(device: Device, items: List<Opened.Decrypted>) {
        val db = device.db
        val applier = ContentApplier(
            db.chatDao(),
            db.userDao(),
            db.messageDao(),
            CrdtOperationApplier(
                db.messageDao(), db.reactionDao(), db.pollDao(), db.checklistDao(), device.hlc, db.pinDao(), db.chatDao(), db.groupDao(),
                selfUserId = { device.userId },
            ),
            polls = db.pollDao(),
        ) { device.userId }
        TestTransactions(db).invoke { items.forEach { applier.apply(it, Instant.ofEpochMilli(SENT_AT)) } }
    }

    @Test
    fun `a 1-1 message sent on one device shows as sent in the same chat on the other`() = runBlocking {
        network.connectAll()
        val envelopes = seal(text("hello bob"), listOf(bob.userId))

        val toBob = open(bob, envelopes.copyFor(bob)).single()
        assertTrue("the peer's copy names no destination", toBob.content.syncDestination.isEmpty)

        val own = open(alice2, envelopes.copyFor(alice2))
        assertEquals(bob.userId, own.single().content.syncDestination.toUlidOrNull().toString())
        applyOn(alice2, own)
        val chat = alice2.db.chatDao().findDirectChat(bob.userId)!!
        assertNull("no chat with the account itself", alice2.db.chatDao().findDirectChat(alice.userId))
        val message = alice2.db.messageDao().get(own.single().envelope.id.toUlidOrNull()!!)!!
        assertEquals(chat.id, message.chatId)
        assertTrue(message.isOutgoing)
        assertEquals(MessageStatus.SENT, message.status)
        assertEquals(0, alice2.db.chatDao().get(chat.id)!!.unreadCount)
    }

    @Test
    fun `every member of a burst carries the destination`() = runBlocking {
        network.connectAll()
        val members = listOf(id(), id())
        val burst = EnvelopeBurst.encode(members.mapIndexed { i, m -> EnvelopeBurst.Item(m, text("backlog $i")) })
        val envelopes = seal(burst, listOf(bob.userId), EnvelopeBurst.burstId(members))

        assertTrue(open(bob, envelopes.copyFor(bob)).all { it.content.syncDestination.isEmpty })
        val own = open(alice2, envelopes.copyFor(alice2))
        assertEquals(2, own.size)
        applyOn(alice2, own)
        val chat = alice2.db.chatDao().findDirectChat(bob.userId)!!
        members.forEach { m ->
            val row = alice2.db.messageDao().get(m)!!
            assertEquals(chat.id, row.chatId)
            assertTrue(row.isOutgoing)
        }
    }

    @Test
    fun `a note to self lands in the note-to-self chat`() = runBlocking {
        network.connectAll()
        val own = open(alice2, seal(text("remember the milk"), emptyList()).copyFor(alice2))
        assertTrue(own.single().content.syncDestination.isEmpty)
        applyOn(alice2, own)
        val note = alice2.db.chatDao().findNoteToSelf()!!
        assertEquals(ChatType.NOTE_TO_SELF, note.type)
        val row = alice2.db.messageDao().get(own.single().envelope.id.toUlidOrNull()!!)!!
        assertEquals(note.id, row.chatId)
        assertTrue(row.isOutgoing)
        assertFalse("nothing became a direct chat", alice2.db.chatDao().findDirectChat(alice.userId) != null)
    }

    @Test
    fun `a 1-1 timer change and an edit made on one device apply to the same chat on the other`() = runBlocking {
        network.connectAll()
        val sentId = id()
        applyOn(alice2, open(alice2, seal(text("see you at 5"), listOf(bob.userId), sentId).copyFor(alice2)))
        val chat = alice2.db.chatDao().findDirectChat(bob.userId)!!

        val timer = Content.newBuilder().setDisappearingTimer(DisappearingTimer.newBuilder().setSeconds(HOUR)).build()
        val timerId = alice.hlc.nextOperationId()
        applyOn(alice2, open(alice2, seal(timer.toByteArray(), listOf(bob.userId), timerId).copyFor(alice2)))
        assertEquals(HOUR.toLong(), alice2.db.chatDao().get(chat.id)!!.disappearingTimerSeconds)
        val notice = alice2.db.messageDao().get(timerId)!!
        assertEquals(chat.id, notice.chatId)
        assertEquals(MessageType.SYSTEM, notice.type)
        assertTrue("my own change reads as mine", notice.isOutgoing)

        val edit = Content.newBuilder().setEdit(
            Edit.newBuilder().setTargetId(ByteString.copyFrom(sentId.toBytes())).setText("see you at 6"),
        ).build()
        val editId = alice.hlc.nextOperationId()
        applyOn(alice2, open(alice2, seal(edit.toByteArray(), listOf(bob.userId), editId).copyFor(alice2)))
        assertEquals("see you at 6", alice2.db.messageDao().get(sentId)!!.body)
        assertEquals(0, alice2.db.chatDao().get(chat.id)!!.unreadCount)
        assertNull("no chat with the account itself", alice2.db.chatDao().findDirectChat(alice.userId))
    }

    @Test
    fun `1-1 traffic from a blocked user is dropped`() = runBlocking {
        network.connectAll()
        val first = seal(text("hi bob"), listOf(bob.userId))
        applyOn(bob, open(bob, first.copyFor(bob)))
        val chat = bob.db.chatDao().findDirectChat(alice.userId)!!
        bob.db.userDao().setBlocked(alice.userId, true, Instant.ofEpochMilli(SENT_AT))

        val blockedId = id()
        applyOn(bob, open(bob, seal(text("why did you block me"), listOf(bob.userId), blockedId).copyFor(bob)))
        assertNull("a blocked sender's message never lands", bob.db.messageDao().get(blockedId))
        assertEquals(1, bob.db.chatDao().get(chat.id)!!.unreadCount)

        bob.db.userDao().setBlocked(alice.userId, false, Instant.ofEpochMilli(SENT_AT))
        val afterId = id()
        applyOn(bob, open(bob, seal(text("sorry"), listOf(bob.userId), afterId).copyFor(bob)))
        assertEquals(chat.id, bob.db.messageDao().get(afterId)!!.chatId)
    }

    @Test
    fun `a stranger's first message opens a message request, a contact's opens a chat`() = runBlocking {
        network.connectAll()
        val at = Instant.ofEpochMilli(SENT_AT)
        bob.db.userDao().upsert(UserEntity(id = alice.userId, displayName = "Alice", isContact = false, createdAt = at, updatedAt = at))
        applyOn(bob, open(bob, seal(text("hi, we met at the conference"), listOf(bob.userId)).copyFor(bob)))
        val request = bob.db.chatDao().findDirectChat(alice.userId)!!
        assertTrue("not in the address book: a request", request.isRequest)
        assertTrue(bob.db.chatDao().observeChatList(archived = false, includeLocked = false).first().none { it.chat.id == request.id })
        assertEquals(listOf(request.id), bob.db.chatDao().observeRequests().first().map { it.chat.id })

        bob.db.chatDao().acceptRequest(request.id, at)
        assertTrue(bob.db.chatDao().observeChatList(archived = false, includeLocked = false).first().any { it.chat.id == request.id })

        val fromBob = SessionEnvelopeSealer(bob.sessions, bob.db.deviceDao(), bob.credentials, testCompressor)
        val payload = OutboxPayload.Envelope(envelopeId = id(), recipients = listOf(alice.userId), content = text("hey"))
        val toAlice2 = (fromBob.seal(payload) as SealResult.Sealed).envelopes.single {
            it.recipient.toUlidOrNull().toString() == alice.userId && it.recipientDevice == alice2.address.deviceId
        }.toBuilder().setSenderUser(ByteString.copyFrom(Ulid.parse(bob.userId).toBytes()))
            .setSenderDevice(bob.address.deviceId).setServerTs(SENT_AT).build()
        applyOn(alice2, open(alice2, toAlice2))
        assertFalse("a contact's chat goes straight to the inbox", alice2.db.chatDao().findDirectChat(bob.userId)!!.isRequest)
    }

    private companion object {
        const val HOUR = 3_600
        const val SENT_AT = 1_700_000_000_000L
    }
}
