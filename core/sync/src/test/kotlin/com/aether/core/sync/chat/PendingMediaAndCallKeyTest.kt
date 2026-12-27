package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.TransferState
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.calls.CallKeyInbox
import com.aether.core.sync.calls.CallKeySender
import com.aether.core.sync.calls.ReceivedCallKey
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [PendingMediaReleaser] (uploaded media leaves the device) and the call-key outbox lane ([CallKeySender]). */
@RunWith(RobolectricTestRunner::class)
class PendingMediaAndCallKeyTest {
    private val h = ChatHarness()
    private lateinit var chat: ChatEntity
    private val releaser = PendingMediaReleaser(h.db.attachmentDao(), h.db.messageDao(), h.dispatcher, h.dispatchers)

    @After
    fun tearDown() = h.close()

    private fun seed() = runBlocking { chat = h.fx.seedChat(h.db) }

    private suspend fun sendImage(): Ulid = h.messages.send(
        chat.id,
        OutgoingContent.Media(listOf(PreparedAttachment(AttachmentKind.IMAGE, "image/webp", "/tmp/x.webp", 10))),
    ).messageId

    private suspend fun markUploaded(messageId: Ulid) {
        val attachment = h.db.messageDao().getWithRelations(messageId)!!.attachments.single()
        h.db.attachmentDao().upsert(attachment.copy(remoteId = h.fx.ulids.next().toString(), transferState = TransferState.UPLOADED))
    }

    private suspend fun outbox() = h.db.outboxDao().observeForChat(chat.id).first()

    @Test
    fun onlyFullyUploadedQueuedMediaIsReleased(): Unit = runBlocking {
        seed()
        val waiting = sendImage()
        val uploaded = sendImage()
        markUploaded(uploaded)
        val unknown = h.fx.ulids.next()

        assertEquals(setOf(uploaded), releaser.releaseReady(setOf(waiting, uploaded, unknown)))
        assertEquals(listOf(uploaded), outbox().map { it.id })

        val scheduled = h.messages.send(
            chat.id,
            OutgoingContent.Media(listOf(PreparedAttachment(AttachmentKind.IMAGE, "image/webp", "/tmp/y.webp", 10))),
            SendOptions(scheduleAt = h.fx.now().plus(Duration.ofHours(1))),
        ).messageId
        markUploaded(scheduled)
        assertTrue(releaser.releaseReady(setOf(scheduled)).isEmpty())
    }

    @Test
    fun startReleasesMessagesAsTheirUploadsComplete(): Unit = runBlocking {
        seed()
        val id = sendImage()
        val job = releaser.start(CoroutineScope(coroutineContext + Dispatchers.Default))
        markUploaded(id)
        withTimeout(10_000) {
            while (outbox().none { it.id == id }) delay(20)
        }
        job.cancel()
        assertEquals(listOf(id), outbox().map { it.id })
    }

    /** Several photos in one message finish uploading one at a time: the last one must release it. */
    @Test
    fun aMessageWithSeveralUploadsLeavesWhenTheLastOneCompletes(): Unit = runBlocking {
        seed()
        val album = listOf("/tmp/x.webp", "/tmp/y.webp").map { PreparedAttachment(AttachmentKind.IMAGE, "image/webp", it, 10) }
        val id = h.messages.send(chat.id, OutgoingContent.Media(album)).messageId
        val (first, second) = h.db.messageDao().getWithRelations(id)!!.orderedAttachments
        suspend fun upload(a: AttachmentEntity) =
            h.db.attachmentDao().upsert(a.copy(remoteId = h.fx.ulids.next().toString(), transferState = TransferState.UPLOADED))
        val other = sendImage()
        val job = releaser.start(CoroutineScope(coroutineContext + Dispatchers.Default))
        upload(first)
        // The watcher has seen the first upload once it has released a later one.
        markUploaded(other)
        withTimeout(10_000) {
            while (outbox().none { it.id == other }) delay(20)
        }
        upload(second)
        withTimeout(10_000) {
            while (outbox().none { it.id == id }) delay(20)
        }
        job.cancel()
    }

    @Test
    fun aFailedUploadFailsItsMessageAndRetryUploadsAgain(): Unit = runBlocking {
        seed()
        val id = sendImage()
        val waiting = sendImage()
        val attachment = h.db.messageDao().getWithRelations(id)!!.attachments.single()
        h.db.attachmentDao().upsert(attachment.copy(transferState = TransferState.FAILED))
        val job = releaser.start(CoroutineScope(coroutineContext + Dispatchers.Default))
        withTimeout(10_000) {
            while (h.db.messageDao().get(id)?.status != MessageStatus.FAILED) delay(20)
        }
        job.cancel()
        assertEquals("an upload still in progress keeps its message queued", MessageStatus.QUEUED, h.db.messageDao().get(waiting)?.status)

        h.messages.retry(id)
        assertEquals(listOf(attachment.id), h.restartedUploads)
        assertEquals(MessageStatus.QUEUED, h.db.messageDao().get(id)?.status)
        assertTrue("nothing leaves before the upload finishes", outbox().none { it.id == id })
    }

    @Test
    fun callKeysTravelOnTheP0LaneAsUrgentSilentEnvelopes(): Unit = runBlocking {
        val sender = CallKeySender(h.outbox, h.clock)
        sender.send(emptyList(), byteArrayOf(1))
        val far = h.fx.now().plus(Duration.ofDays(1))
        assertTrue(h.db.outboxDao().ready(far, 10).isEmpty())

        sender.send(listOf(Fixtures.PEER, Fixtures.PEER, Fixtures.SELF), byteArrayOf(4, 5, 6))
        val row = h.db.outboxDao().ready(far, 10).single()
        assertEquals(OutboxKind.CALL_SIGNAL, row.kind)
        assertEquals(OutboxPriority.P0_CALL_SIGNALING, row.priority)
        val envelope = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope
        assertEquals(listOf(Fixtures.PEER, Fixtures.SELF), envelope.recipients)
        assertTrue(envelope.flags and EncryptedMessage.Flag.URGENT_VALUE != 0)
        assertTrue(envelope.flags and EncryptedMessage.Flag.SILENT_VALUE != 0)
        val content = Content.parseFrom(envelope.content)
        assertArrayEquals(byteArrayOf(4, 5, 6), content.callKey.toByteArray())
        assertEquals(h.clock.nowMillis(), content.sentAt)
    }

    @Test
    fun callKeyInboxKeepsKeysForACallThatStartsListeningLater(): Unit = runBlocking {
        val inbox = CallKeyInbox()
        inbox.deliver(ReceivedCallKey(Fixtures.PEER, 2, byteArrayOf(1)))
        val received = async(start = CoroutineStart.UNDISPATCHED) { inbox.keys.take(2).toList() }
        yield()
        inbox.deliver(ReceivedCallKey(Fixtures.PEER, 3, byteArrayOf(9)))
        val keys = received.await()
        assertEquals("the key that beat the call, then the live one", listOf(2, 3), keys.map { it.senderDevice })
        assertArrayEquals(byteArrayOf(9), keys.last().envelope)
        assertFalse(keys.last().toString().contains("9"))
    }
}
