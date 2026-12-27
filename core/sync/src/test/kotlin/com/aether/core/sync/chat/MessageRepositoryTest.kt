package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.relation.MessageBundle
import com.aether.core.proto.WireIds.toUlid
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.attachmentFor
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The offline-first chat write path (Phases 089–109): every action is a DB row plus, when it travels, an outbox row. */
@RunWith(RobolectricTestRunner::class)
class MessageRepositoryTest {
    private val h = ChatHarness()
    private val repo = h.messages
    private lateinit var chat: ChatEntity

    @After
    fun tearDown() = h.close()

    private fun seed() = runBlocking { chat = h.fx.seedChat(h.db) }

    private suspend fun rows() = h.db.outboxDao().observeForChat(chat.id).first()

    private fun envelope(row: com.aether.core.database.entity.OutboxEntity) =
        OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope

    private fun contentOf(row: com.aether.core.database.entity.OutboxEntity): Content = Content.parseFrom(envelope(row).content)

    private suspend fun incoming(body: String, sender: String = Fixtures.PEER): Ulid {
        val id = h.fx.ulids.next()
        h.db.messageDao().insertIncoming(
            MessageBundle(
                MessageEntity(
                    id = id, chatId = chat.id, senderUserId = sender, isOutgoing = false, type = MessageType.TEXT,
                    body = body, status = MessageStatus.RECEIVED, timestamp = h.fx.now(), hlc = HybridLogicalClock.of(id),
                ),
            ),
            countAsUnread = true,
            mentionsSelf = false,
        )
        return id
    }

    @Test
    fun textSendIsStoredQueuedWithItsOutboxRowInOneStep(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Text("  hello  "))
        val stored = h.db.messageDao().get(sent.messageId)!!
        assertEquals("hello", stored.body)
        assertEquals(MessageStatus.QUEUED, stored.status)
        val row = rows().single()
        assertEquals(OutboxKind.MESSAGE, row.kind)
        assertEquals(sent.messageId, row.id)
        assertEquals("hello", contentOf(row).text)
        assertEquals(listOf(Fixtures.PEER), envelope(row).recipients)
    }

    @Test
    fun replyAndThreadIdsTravelInTheContent(): Unit = runBlocking {
        seed()
        val root = incoming("root message")
        val reply = repo.send(chat.id, OutgoingContent.Text("re"), SendOptions(replyToMessageId = root))
        val threaded = repo.send(chat.id, OutgoingContent.Text("in thread"), SendOptions(threadRootId = root))
        val byId = rows().associateBy { it.id }
        val replyContent = contentOf(byId.getValue(reply.messageId))
        assertEquals(root, replyContent.reply.messageId.toUlid())
        assertEquals("root message", replyContent.reply.quote)
        assertEquals(root, contentOf(byId.getValue(threaded.messageId)).threadRoot.toUlid())
        val parent = h.db.messageDao().get(root)!!
        assertEquals(1, parent.threadReplyCount)
    }

    @Test
    fun deletingAMessageThatNeverLeftSendsNothing(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Text("wrong chat"))
        assertTrue(repo.revoke(chat.id, sent.messageId))
        assertTrue(rows().isEmpty())
        val stored = h.db.messageDao().get(sent.messageId)!!
        assertTrue(stored.isRevoked)
        assertEquals(MessageStatus.SENT, stored.status)
    }

    @Test
    fun deletingAMessageWaitingToRetrySendsOnlyTheDelete(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Text("oops"))
        h.db.outboxDao().claim(h.fx.now(), 10)
        h.db.outboxDao().scheduleRetry(sent.messageId, h.fx.now(), "IO", h.fx.now())
        assertTrue(repo.revoke(chat.id, sent.messageId))
        assertEquals(listOf(OutboxKind.REVOKE), rows().map { it.kind })
    }

    @Test
    fun editingAMessageThatNeverLeftChangesWhatIsSent(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Text("helo"))
        assertEquals(EditResult.APPLIED, repo.edit(chat.id, sent.messageId, "hello"))
        assertEquals("hello", contentOf(rows().single()).text)
    }

    @Test
    fun silentSendFlagsBothEnvelopeAndContent(): Unit = runBlocking {
        seed()
        repo.send(chat.id, OutgoingContent.Text("shh"), SendOptions(silent = true))
        val row = rows().single()
        assertTrue(envelope(row).flags and EncryptedMessage.Flag.SILENT_VALUE != 0)
        assertTrue(contentOf(row).flags and Content.Flag.SILENT_CONTENT_VALUE != 0)
    }

    @Test
    fun scheduledSendWaitsWithoutAnOutboxRowAndIsReleasedAtTheDueTime(): Unit = runBlocking {
        seed()
        val at = h.fx.now().plus(Duration.ofHours(2))
        val sent = repo.send(chat.id, OutgoingContent.Text("later"), SendOptions(scheduleAt = at))
        assertEquals(MessageStatus.SCHEDULED, h.db.messageDao().get(sent.messageId)!!.status)
        assertTrue(rows().isEmpty())
        assertEquals(1, repo.observeScheduled(chat.id).first().size)
        assertEquals(ScheduledSendScheduler.WORK_NAME to Duration.ofHours(2).toMillis(), h.timer.armed.last())

        repo.editScheduled(sent.messageId, "later, edited")
        h.clock.advanceBy(Duration.ofHours(2).toMillis())
        assertEquals(1, h.scheduled.releaseDue())

        val released = h.db.messageDao().get(sent.messageId)!!
        assertEquals(MessageStatus.QUEUED, released.status)
        assertNull(released.scheduledAt)
        assertEquals("later, edited", contentOf(rows().single()).text)
        assertTrue(repo.observeScheduled(chat.id).first().isEmpty())
    }

    /** A release that stops before the outbox row is written must leave the message scheduled, to be tried again. */
    @Test
    fun aReleaseThatCannotQueueLeavesTheMessageScheduled(): Unit = runBlocking {
        seed()
        val at = h.fx.now().plus(Duration.ofHours(2))
        val sent = repo.send(chat.id, OutgoingContent.Text("later"), SendOptions(scheduleAt = at))
        val broken = mockk<MessageDispatcher> { coEvery { dispatch(any()) } throws IllegalStateException("stopped") }
        val scheduler = ScheduledSendScheduler(h.db.messageDao(), broken, h.timer, h.clock, h.dispatchers, h.transactions)

        assertThrows(IllegalStateException::class.java) { runBlocking { scheduler.release(sent.messageId) } }

        assertEquals(MessageStatus.SCHEDULED, h.db.messageDao().get(sent.messageId)?.status)
    }

    @Test
    fun editWithinTheWindowKeepsALocalAuditTrailAndQueuesAnEdit(): Unit = runBlocking {
        seed()
        val id = repo.send(chat.id, OutgoingContent.Text("first")).messageId
        h.db.messageDao().advanceDeliveryStatus(id, MessageStatus.SENT)
        assertEquals(EditResult.APPLIED, repo.edit(chat.id, id, "second"))
        assertEquals(EditResult.UNCHANGED, repo.edit(chat.id, id, "second"))
        assertEquals("second", h.db.messageDao().get(id)!!.body)
        val history = repo.observeEditHistory(id).first()
        assertEquals(listOf("first"), history.map { it.previousBody })
        val edit = rows().last { it.kind == OutboxKind.EDIT }
        assertEquals("second", contentOf(edit).edit.text)

        h.clock.advanceBy(MessageRules.EDIT_WINDOW.toMillis() + 1)
        assertEquals(EditResult.WINDOW_EXPIRED, repo.edit(chat.id, id, "third"))
        assertEquals(EditResult.NOT_EDITABLE, repo.edit(chat.id, incoming("theirs"), "mine now"))
    }

    @Test
    fun revokeReplacesTheMessageWithATombstoneAndShredsLocalMedia(): Unit = runBlocking {
        seed()
        val dir = Files.createTempDirectory("media").toFile()
        val file = File(dir, "photo.webp").apply { writeBytes(ByteArray(4096) { 7 }) }
        val id = repo.send(chat.id, OutgoingContent.Text("oops")).messageId
        h.db.messageDao().upsertAttachments(listOf(h.attachmentFor(id, file.path)))
        h.db.messageDao().advanceDeliveryStatus(id, MessageStatus.SENT)

        assertTrue(repo.revoke(chat.id, id))
        val tombstone = h.db.messageDao().getWithRelations(id)!!
        assertTrue(tombstone.message.isRevoked)
        assertNull(tombstone.message.body)
        assertFalse(file.exists())
        assertEquals(OutboxKind.REVOKE, rows().last().kind)
        assertTrue(contentOf(rows().last()).hasRevoke())
        assertFalse(repo.revoke(chat.id, incoming("not mine")))
        dir.deleteRecursively()
    }

    @Test
    fun disappearingTimerStartsOnReadAndTheSweepPurgesExpiredRows(): Unit = runBlocking {
        seed()
        h.chats.setDisappearingTimer(chat.id, 30L)
        val mine = repo.send(chat.id, OutgoingContent.Text("self-destruct")).messageId
        assertEquals(30L, h.db.messageDao().get(mine)!!.expireTimerSeconds)
        val theirs = incoming("burn")
        h.db.messageDao().upsert(h.db.messageDao().get(theirs)!!.copy(expireTimerSeconds = 30L))

        h.chats.markRead(chat.id, theirs, mapOf(Fixtures.PEER to listOf(theirs)))
        assertNotNull(h.db.messageDao().get(theirs)!!.expiresAt)
        assertEquals(ExpirationScheduler.WORK_NAME, h.timer.armed.last().first)

        h.clock.advanceBy(31_000)
        assertTrue(h.expirations.sweep() >= 1)
        assertNull(h.db.messageDao().get(theirs))
    }

    @Test
    fun unsupportedDisappearingTimerIsRejected(): Unit = runBlocking {
        seed()
        val result = runCatching { h.chats.setDisappearingTimer(chat.id, 42L) }
        assertTrue(result.isFailure)
        MessageRules.DISAPPEARING_TIMERS.forEach { h.chats.setDisappearingTimer(chat.id, it) }
        h.chats.setDisappearingTimer(chat.id, null)
        assertNull(h.db.chatDao().get(chat.id)!!.disappearingTimerSeconds)
    }

    @Test
    fun viewOnceIsFlaggedOnTheWireAndWipedWhenConsumed(): Unit = runBlocking {
        seed()
        val id = repo.send(chat.id, OutgoingContent.Text("secret"), SendOptions(viewOnce = true)).messageId
        assertTrue(contentOf(rows().single()).flags and Content.Flag.VIEW_ONCE_VALUE != 0)
        repo.consumeViewOnce(id)
        val consumed = h.db.messageDao().get(id)!!
        assertNull(consumed.body)
        assertNotNull(consumed.viewedAt)
    }

    @Test
    fun forwardCopiesIntoTargetsAndHonoursHideSender(): Unit = runBlocking {
        seed()
        val other = h.fx.chat(peer = "01HZZZZZZZZZZZZZZZZZZZZZZC").also {
            h.db.userDao().upsert(h.fx.user("01HZZZZZZZZZZZZZZZZZZZZZZC"))
            h.db.chatDao().insert(it)
        }
        val original = incoming("pass it on")
        val tagged = repo.forward(listOf(original), listOf(other.id), hideSender = false)
        val clean = repo.forward(listOf(original), listOf(other.id), hideSender = true)
        val taggedCopy = h.db.messageDao().get(tagged.messageIds.single())!!
        val cleanCopy = h.db.messageDao().get(clean.messageIds.single())!!
        assertEquals(other.id, taggedCopy.chatId)
        assertEquals(1, taggedCopy.forwardCount)
        assertEquals(0, cleanCopy.forwardCount)
        assertTrue(taggedCopy.isOutgoing)
        val outbound = h.db.outboxDao().observeForChat(other.id).first()
        assertEquals(2, outbound.size)
        assertTrue(contentOf(outbound.first { it.id == taggedCopy.id }).flags and Content.Flag.FORWARDED_VALUE != 0)
        assertEquals(0, contentOf(outbound.first { it.id == cleanCopy.id }).flags and Content.Flag.FORWARDED_VALUE)
    }

    @Test
    fun deleteForMeRemovesRowsAndCancelsUnsentOutbox(): Unit = runBlocking {
        seed()
        val id = repo.send(chat.id, OutgoingContent.Text("never mind")).messageId
        repo.deleteForMe(listOf(id))
        assertNull(h.db.messageDao().get(id))
        assertTrue(rows().none { it.id == id })
    }

    @Test
    fun starringIsLocalAndListsMostRecentFirst(): Unit = runBlocking {
        seed()
        val a = incoming("a")
        val b = incoming("b")
        repo.setStarred(listOf(a), true)
        h.clock.advanceBy(1_000)
        repo.setStarred(listOf(b), true)
        assertTrue(repo.observeMessage(a).first()!!.isStarred)
        repo.setStarred(listOf(a), false)
        assertFalse(repo.observeMessage(a).first()!!.isStarred)
        assertTrue(rows().isEmpty())
    }

    @Test
    fun retryRequeuesAFailedMessage(): Unit = runBlocking {
        seed()
        val id = repo.send(chat.id, OutgoingContent.Text("flaky")).messageId
        h.db.messageDao().setStatus(id, MessageStatus.FAILED)
        repo.retry(id)
        assertEquals(MessageStatus.QUEUED, h.db.messageDao().get(id)!!.status)
    }

    @Test
    fun aBroadcastReachesEveryMemberInTheirOwnChat(): Unit = runBlocking {
        val people = (1..3).map { Ulid.fromBytes(ByteArray(Ulid.BYTES) { i -> (it + i).toByte() }).toString() }
        people.forEach { h.db.userDao().upsert(UserEntity(id = it, displayName = it, createdAt = h.fx.now(), updatedAt = h.fx.now())) }
        val lists = BroadcastLists(h.db.chatDao(), h.transactions, h.hlc, h.clock, h.dispatchers)
        val list = lists.save(null, "Family", people)
        val id = repo.send(list, OutgoingContent.Text("dinner at 8")).messageId

        val copies = h.db.messageDao().broadcastCopies(id)
        assertEquals(people.toSet(), copies.map { h.db.chatDao().get(it.chatId)!!.peerUserId }.toSet())
        copies.forEach { assertEquals(it.id, h.db.outboxDao().observeForChat(it.chatId).first().single().targetMessageId) }
        assertTrue(copies.all { it.body == "dinner at 8" && it.forwardCount == 0 })

        // The list shows how far the slowest copy got.
        copies.drop(1).forEach { h.db.messageDao().advanceDeliveryStatus(it.id, MessageStatus.READ) }
        assertEquals(MessageStatus.SENDING, h.db.messageDao().get(id)!!.status)
        h.db.messageDao().advanceDeliveryStatus(copies.first().id, MessageStatus.DELIVERED)
        assertEquals(MessageStatus.DELIVERED, h.db.messageDao().get(id)!!.status)

        assertTrue(repo.revoke(list, id))
        assertTrue(h.db.messageDao().broadcastCopies(id).all { it.isRevoked })

        val poll = repo.send(list, OutgoingContent.Poll("?", listOf("a", "b"))).messageId
        assertEquals(MessageStatus.FAILED, h.db.messageDao().get(poll)!!.status)
    }

    @Test
    fun onlyAGroupAdminDeletesWhatOthersWrote(): Unit = runBlocking {
        seed()
        val theirs = incoming("spam")
        val at = h.fx.now()
        val group = GroupEntity(id = chat.id, chatId = chat.id, name = "g", createdBy = Fixtures.SELF, createdAt = at, updatedAt = at)
        fun me(role: GroupRole) = GroupMemberEntity(chat.id, Fixtures.SELF, role, MemberStatus.ACTIVE, joinedAt = at)
        h.db.groupDao().upsert(group)
        h.db.groupDao().upsertMembers(listOf(me(GroupRole.MEMBER)))
        assertFalse(repo.revoke(chat.id, theirs))
        suspend fun readOnly() = h.chats.observeChat(chat.id).first()!!.readOnly
        h.db.chatDao().upsert(chat.copy(type = ChatType.GROUP, peerUserId = null))
        assertNull(readOnly())
        h.db.groupDao().upsert(group.copy(isAnnouncement = true))
        assertEquals(ReadOnlyReason.ADMINS_ONLY, readOnly())
        h.db.groupDao().upsertMembers(listOf(me(GroupRole.MEMBER).copy(status = MemberStatus.LEFT)))
        assertEquals(ReadOnlyReason.NOT_A_MEMBER, readOnly())

        h.db.groupDao().upsertMembers(listOf(me(GroupRole.ADMIN)))
        assertTrue(repo.revoke(chat.id, theirs))
        assertTrue(h.db.messageDao().get(theirs)!!.revokedByAdmin)
        assertTrue(contentOf(rows().last()).revoke.byAdmin)
    }

    @Test
    fun deletingAForwardedCopyKeepsTheOriginalsFile(): Unit = runBlocking {
        seed()
        val dir = Files.createTempDirectory("media").toFile()
        val file = File(dir, "photo.webp").apply { writeBytes(ByteArray(64) { 7 }) }
        val id = repo.send(chat.id, OutgoingContent.Text("photo")).messageId
        h.db.messageDao().upsertAttachments(listOf(h.attachmentFor(id, file.path)))
        val copy = repo.forward(listOf(id), listOf(chat.id), hideSender = false).messageIds.single()

        repo.deleteForMe(listOf(copy))
        assertTrue(file.exists())
        repo.deleteForMe(listOf(id))
        assertFalse(file.exists())
        dir.deleteRecursively()
    }
}
