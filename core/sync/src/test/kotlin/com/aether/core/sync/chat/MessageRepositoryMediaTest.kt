package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.common.media.MediaRetention
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageBundle
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import java.io.File
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Media sends, forwarding of media, scheduled-message edits and the read-side helpers of [RoomMessageRepository]. */
@RunWith(RobolectricTestRunner::class)
class MessageRepositoryMediaTest {
    private val h = ChatHarness()
    private val repo = h.messages
    private lateinit var chat: ChatEntity

    @After
    fun tearDown() = h.close()

    private fun seed() = runBlocking { chat = h.fx.seedChat(h.db) }

    private suspend fun outboxRows(chatId: Ulid = chat.id) = h.db.outboxDao().observeForChat(chatId).first()

    private fun image(path: String = "/tmp/a.webp") = PreparedAttachment(
        kind = AttachmentKind.IMAGE,
        mimeType = "image/webp",
        localPath = path,
        sizeBytes = 2048,
        width = 640,
        height = 480,
        thumbHash = byteArrayOf(1, 2, 3),
        fileName = "a.webp",
        isHd = true,
    )

    private suspend fun incoming(body: String, sender: String = Fixtures.PEER, thread: Ulid? = null): Ulid {
        val id = h.fx.ulids.next()
        h.db.messageDao().insertIncoming(
            MessageBundle(
                MessageEntity(
                    id = id, chatId = chat.id, senderUserId = sender, isOutgoing = false, type = MessageType.TEXT,
                    body = body, status = MessageStatus.RECEIVED, timestamp = h.fx.now(), hlc = HybridLogicalClock.of(id),
                    threadRootId = thread,
                ),
            ),
            countAsUnread = true,
            mentionsSelf = false,
        )
        return id
    }

    @Test
    fun mediaSendStoresPendingAttachmentsAndWaitsForTheUpload(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Media(listOf(image()), caption = "  look  "))
        val stored = h.db.messageDao().getWithRelations(sent.messageId)!!
        assertEquals(MessageType.IMAGE, stored.message.type)
        assertEquals("look", stored.message.body)
        val attachment = stored.attachments.single()
        assertEquals(sent.pendingUploads.single(), attachment.id)
        assertEquals(TransferState.PENDING_UPLOAD, attachment.transferState)
        assertEquals("/tmp/a.webp", attachment.localPath)
        assertEquals(640, attachment.width)
        assertEquals("a.webp", attachment.fileName)
        assertTrue(attachment.isHd)
        assertArrayEquals(byteArrayOf(1, 2, 3), attachment.thumbHash!!.toByteArray())
        assertTrue("no outbox row until the media is uploaded", outboxRows().isEmpty())
        assertEquals(sent.messageId, h.db.chatDao().get(chat.id)!!.lastMessageId)
    }

    @Test
    fun severalAttachmentsBecomeAnAlbumWithoutCaption(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Media(listOf(image("/tmp/1"), image("/tmp/2")), caption = "   "))
        val stored = h.db.messageDao().getWithRelations(sent.messageId)!!
        assertEquals(MessageType.ALBUM, stored.message.type)
        assertNull(stored.message.body)
        assertEquals(listOf("/tmp/1", "/tmp/2"), stored.orderedAttachments.map { it.localPath })
        assertEquals(2, sent.pendingUploads.size)
    }

    @Test
    fun forwardingMediaReusesUploadedBlobsAndHoldsUnuploadedOnes(): Unit = runBlocking {
        seed()
        val other = h.fx.chat(peer = OTHER).also {
            h.db.userDao().upsert(h.fx.user(OTHER))
            h.db.chatDao().insert(it)
        }
        val pending = repo.send(chat.id, OutgoingContent.Media(listOf(image())))
        val uploadedMessage = repo.send(chat.id, OutgoingContent.Media(listOf(image("/tmp/b.webp"))))
        val uploaded = h.db.messageDao().getWithRelations(uploadedMessage.messageId)!!.attachments.single()
        h.db.attachmentDao().upsert(uploaded.copy(remoteId = h.fx.ulids.next().toString(), transferState = TransferState.UPLOADED))

        val result = repo.forward(listOf(pending.messageId, uploadedMessage.messageId), listOf(other.id), hideSender = false)
        assertEquals(2, result.messageIds.size)
        val copies = result.messageIds.map { h.db.messageDao().getWithRelations(it)!! }
        val pendingCopy = copies.single { it.attachments.single().remoteId == null }
        val uploadedCopy = copies.single { it.attachments.single().remoteId != null }
        assertEquals(listOf(pendingCopy.attachments.single().id), result.pendingUploads)
        assertEquals(TransferState.PENDING_UPLOAD, pendingCopy.attachments.single().transferState)
        assertEquals(TransferState.UPLOADED, uploadedCopy.attachments.single().transferState)
        assertTrue(copies.all { it.message.chatId == other.id && it.message.isOutgoing })
        assertEquals(listOf(uploadedCopy.message.id), outboxRows(other.id).map { it.id })
    }

    @Test
    fun forwardingMediaNearItsServerExpiryUploadsTheLocalCopyAgain(): Unit = runBlocking {
        seed()
        val other = h.fx.chat(peer = OTHER).also {
            h.db.userDao().upsert(h.fx.user(OTHER))
            h.db.chatDao().insert(it)
        }
        val local = File.createTempFile("old", ".webp").apply { writeBytes(ByteArray(16)) }
        val kept = repo.send(chat.id, OutgoingContent.Media(listOf(image(local.absolutePath)))).messageId
        val gone = repo.send(chat.id, OutgoingContent.Media(listOf(image("/tmp/deleted-long-ago.webp")))).messageId
        listOf(kept, gone).forEach { id ->
            val a = h.db.messageDao().getWithRelations(id)!!.attachments.single()
            h.db.attachmentDao().upsert(
                a.copy(
                    remoteId = h.fx.ulids.next().toString(),
                    mediaKey = ByteArray(32).toImmutableBytes(),
                    transferState = TransferState.UPLOADED,
                ),
            )
        }
        h.clock.advanceBy(MediaRetention.REUSE_WINDOW_MILLIS)

        val result = repo.forward(listOf(kept, gone), listOf(other.id), hideSender = false)
        val copies = result.messageIds.map { h.db.messageDao().getWithRelations(it)!!.attachments.single() }
        val reuploaded = copies.single { it.localPath == local.absolutePath }
        assertNull("the old object is not handed on", reuploaded.remoteId)
        assertNull("a fresh key is generated for the new upload", reuploaded.mediaKey)
        assertEquals(TransferState.PENDING_UPLOAD, reuploaded.transferState)
        assertEquals(listOf(reuploaded.id), result.pendingUploads)
        val withoutCopy = copies.single { it.localPath != local.absolutePath }
        assertNotNull("without a local copy the pointer is all there is", withoutCopy.remoteId)
        local.delete()
    }

    @Test
    fun rescheduleMovesOnlyScheduledMessagesAndRejectsThePast(): Unit = runBlocking {
        seed()
        val at = h.fx.now().plus(Duration.ofHours(1))
        val scheduled = repo.send(chat.id, OutgoingContent.Text("later"), SendOptions(scheduleAt = at)).messageId
        val later = at.plus(Duration.ofHours(3))
        repo.reschedule(scheduled, later)
        assertEquals(later, h.db.messageDao().get(scheduled)!!.scheduledAt)

        assertThrows(IllegalArgumentException::class.java) { runBlocking { repo.reschedule(scheduled, h.fx.now().minusSeconds(1)) } }

        val immediate = repo.send(chat.id, OutgoingContent.Text("now")).messageId
        repo.reschedule(immediate, later)
        assertNull(h.db.messageDao().get(immediate)!!.scheduledAt)
        repo.editScheduled(immediate, "changed")
        assertEquals("now", h.db.messageDao().get(immediate)!!.body)
        repo.editScheduled(scheduled, "   ")
        assertEquals("later", h.db.messageDao().get(scheduled)!!.body)
    }

    @Test
    fun retryIgnoresMessagesThatHaveNotFailed(): Unit = runBlocking {
        seed()
        val id = repo.send(chat.id, OutgoingContent.Text("fine")).messageId
        h.db.messageDao().setStatus(id, MessageStatus.SENT)
        repo.retry(id)
        assertEquals(MessageStatus.SENT, h.db.messageDao().get(id)!!.status)
        repo.retry(h.fx.ulids.next())
    }

    @Test
    fun closePollStampsTheClosingTime(): Unit = runBlocking {
        seed()
        val sent = repo.send(chat.id, OutgoingContent.Poll("Lunch?", listOf("Pizza", "Sushi")))
        val poll = h.db.messageDao().getWithRelations(sent.messageId)!!.poll!!.poll
        assertNull(poll.closedAt)
        h.clock.advanceBy(5_000)
        repo.closePoll(poll.id)
        assertEquals(h.fx.now(), h.db.pollDao().get(poll.id)!!.closedAt)
    }

    @Test
    fun readHelpersReflectTheTimeline(): Unit = runBlocking {
        seed()
        val first = incoming("one")
        val cutoff = h.fx.now()
        h.clock.advanceBy(1_000)
        val root = incoming("two")
        h.clock.advanceBy(1_000)
        incoming("reply", sender = Fixtures.SELF, thread = root)
        h.clock.advanceBy(1_000)
        incoming("reply 2", thread = root)

        assertEquals(0, repo.timelinePositionOf(root))
        assertEquals(1, repo.timelinePositionOf(first))
        assertEquals("thread replies are not on the timeline", 1, repo.countNewerThan(chat.id, cutoff))
        val participants = repo.observeThreadParticipants(chat.id).first()
        assertEquals(setOf(Fixtures.SELF, Fixtures.PEER), participants.getValue(root).toSet())

        repo.react(chat.id, first, "👍", remove = false)
        val reactions = repo.observeReactions(first).first()
        assertEquals("👍", reactions.single().emoji)
        assertNotNull(repo.thread(chat.id, root).first())
        assertNotNull(repo.starred().first())
        assertNotNull(repo.sharedMedia(chat.id, listOf(MessageType.IMAGE)).first())
        assertNotNull(repo.timeline(chat.id, initialPosition = 10).first())
    }

    private companion object {
        const val OTHER = "01HZZZZZZZZZZZZZZZZZZZZZZC"
    }
}
