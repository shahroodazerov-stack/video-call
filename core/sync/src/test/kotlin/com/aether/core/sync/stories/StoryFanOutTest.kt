package com.aether.core.sync.stories

import com.aether.core.common.id.Ulid
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.model.StoryMediaType
import com.aether.core.database.model.TransferState
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.storyContent
import com.aether.core.proto.wire.storyFrame
import com.aether.core.sync.fanout.SenderKeyShareLedger
import com.aether.core.sync.groups.Device
import com.aether.core.sync.groups.GroupNetwork
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Phase 161 end to end: real outboxes, Sender-Key sealing, relay fan-out ([com.aether.core.sync.groups.SimRelay]),
 * openers and appliers on every device. A story is one ciphertext for its audience, expires after 24 hours, and its
 * chain rotates when the audience shrinks.
 */
@RunWith(RobolectricTestRunner::class)
class StoryFanOutTest {
    private val net = GroupNetwork()
    private val alice = net.device("alice")
    private val alicePhone = net.device("alice-2", userId = alice.userId, deviceId = 2)
    private val bob = net.device("bob")
    private val carol = net.device("carol")
    private val dave = net.device("dave")

    init {
        runBlocking { net.connectAll() }
    }

    private fun Device.storySends() = sentFrames.map { it.send }.filter { it.type == EncryptedMessage.Type.SENDER_KEY }

    private fun Device.storyIds(author: Device): List<Ulid> = runBlocking {
        db.storyDao().activeByAuthor(author.userId, net.now()).map { it.id }
    }

    private suspend fun Device.postText(text: String, audience: StoryAudience = StoryAudience.ALL_CONTACTS): Ulid =
        stories.post(StoryDraft(audience, text = text, styleSpec = StoryStyle("serif", listOf(0xFF112233.toInt())).encode()))

    @Test
    fun `a story is one sender-key envelope for every contact and expires on the relay after 24 hours`() = runBlocking<Unit> {
        val id = alice.postText("sunrise")
        net.deliverAll()

        val send = alice.storySends().single { !it.fanoutRecipients.isEmpty }
        val audience = WireIds.unpackIds(send.fanoutRecipients).map(Ulid::toString).toSet()
        assertEquals(setOf(bob.userId, carol.userId, dave.userId, alice.userId), audience)
        val story = requireNotNull(alice.db.storyDao().get(id))
        assertEquals(story.createdAt.plusSeconds(StoryRules.TTL_SECONDS.toLong()).toEpochMilli(), send.expiresAt)
        assertEquals(TransferState.UPLOADED, story.transferState)

        listOf(bob, carol, dave).forEach { viewer ->
            val received = requireNotNull(viewer.db.storyDao().get(id)) { "${viewer.name} missed the story" }
            assertFalse(received.isOutgoing)
            assertEquals("sunrise", received.body)
            assertEquals(StoryMediaType.TEXT_CARD, received.mediaType)
            assertEquals("serif", StoryStyle.decode(received.styleSpec)?.font)
            assertTrue(viewer.failures().isEmpty())
        }
        // Our other device shows it as our own story.
        assertTrue(requireNotNull(alicePhone.db.storyDao().get(id)).isOutgoing)

        // A second story reuses the chain: no new SKDM, again exactly one envelope.
        val skdms = alice.sentFrames.count { it.send.type == EncryptedMessage.Type.SENDER_KEY_DISTRIBUTION }
        alice.postText("noon")
        net.deliverAll()
        assertEquals(skdms, alice.sentFrames.count { it.send.type == EncryptedMessage.Type.SENDER_KEY_DISTRIBUTION })
        assertEquals(2, bob.storyIds(alice).size)
    }

    @Test
    fun `close friends and only-share-with lists limit who receives the story`() = runBlocking<Unit> {
        alice.stories.setAudience(AudienceListType.CLOSE_FRIENDS, listOf(bob.userId))
        val close = alice.postText("just us", StoryAudience.CLOSE_FRIENDS)
        alice.stories.setAudience(AudienceListType.EXCEPT, listOf(carol.userId))
        val except = alice.postText("not carol", StoryAudience.CONTACTS_EXCEPT)
        net.deliverAll()

        assertEquals(StoryAudience.CLOSE_FRIENDS, bob.db.storyDao().get(close)?.audience)
        assertNull(carol.db.storyDao().get(close))
        assertNull(dave.db.storyDao().get(close))
        assertNotNull(dave.db.storyDao().get(except))
        assertNull(carol.db.storyDao().get(except))
    }

    @Test
    fun `shrinking the audience rotates the chain so a removed viewer cannot read later stories`() = runBlocking<Unit> {
        alice.stories.setAudience(AudienceListType.ONLY_SHARE_WITH, listOf(bob.userId, carol.userId))
        alice.postText("both", StoryAudience.ONLY_SHARE_WITH)
        net.deliverAll()
        val distribution = alice.storyDistributions.distribution(StoryAudience.ONLY_SHARE_WITH)
        val before = requireNotNull(SenderKeyShareLedger(alice.db.dbMetaDao(), net.clock).load(distribution))
        assertEquals(1, bob.storyIds(alice).size)
        assertEquals(1, carol.storyIds(alice).size)

        alice.stories.setAudience(AudienceListType.ONLY_SHARE_WITH, listOf(bob.userId))
        val secret = alice.postText("bob only", StoryAudience.ONLY_SHARE_WITH)
        net.deliverAll()
        val after = requireNotNull(SenderKeyShareLedger(alice.db.dbMetaDao(), net.clock).load(distribution))
        assertNotEquals("chain rotated", before.keyId, after.keyId)
        assertEquals(1L, alice.storyDistributions.epoch(distribution))
        assertNotNull(bob.db.storyDao().get(secret))

        // Even handed the ciphertext (a compromised relay), carol cannot open it with her old chain.
        val leaked = alice.storySends().last().toBuilder()
            .clearFanoutRecipients()
            .setSenderUser(Ulid.parse(alice.userId).toByteString())
            .setSenderDevice(1)
            .build()
        assertFalse(carol.receive(leaked))
        assertNull(carol.db.storyDao().get(secret))
        assertTrue(carol.failures().any { it.startsWith("DECRYPT_") })
    }

    @Test
    fun `media is uploaded encrypted and fetched preview first`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("draft").toFile()
        val main = File(dir, "main.webp").apply { writeBytes(ByteArray(4_000) { it.toByte() }) }
        val preview = File(dir, "preview.webp").apply { writeBytes(ByteArray(300) { 7 }) }
        val thumb = byteArrayOf(1, 2, 3)
        val id = alice.stories.post(
            StoryDraft(StoryAudience.ALL_CONTACTS, "caption", StoryDraftMedia(main, preview, "image/webp", 1080, 1920, thumb)),
        )
        net.deliverAll()
        assertEquals(2, net.media.uploads.size)

        val received = requireNotNull(bob.db.storyDao().get(id))
        assertEquals(StoryMediaType.IMAGE, received.mediaType)
        assertEquals(TransferState.REMOTE, received.transferState)
        assertArrayEquals(thumb, received.thumbHash?.toByteArray())
        assertEquals(4_000L, received.sizeBytes)
        assertEquals(1, bob.db.storyDao().prefetchCandidates(net.now(), 10).size)

        val previewPath = requireNotNull(bob.stories.fetchMedia(id, preview = true))
        assertArrayEquals(preview.readBytes(), File(previewPath).readBytes())
        val mainPath = requireNotNull(bob.stories.fetchMedia(id, preview = false))
        assertArrayEquals(main.readBytes(), File(mainPath).readBytes())
        assertEquals(TransferState.DOWNLOADED, bob.db.storyDao().get(id)?.transferState)
    }

    @Test
    fun `an interrupted upload resumes and then fans out`() = runBlocking<Unit> {
        val main = Files.createTempFile("story", ".webp").toFile().apply { writeBytes(ByteArray(100) { 1 }) }
        net.media.online = false
        val id = alice.stories.post(StoryDraft(StoryAudience.ALL_CONTACTS, media = StoryDraftMedia(main, null, "image/webp", 10, 10, null)))
        net.deliverAll()
        assertEquals(TransferState.FAILED, alice.db.storyDao().get(id)?.transferState)
        assertNull(bob.db.storyDao().get(id))

        net.media.online = true
        assertEquals(0, alice.stories.resumeUnpublished())
        net.deliverAll()
        assertNotNull(bob.db.storyDao().get(id))
    }

    @Test
    fun `view receipts reach the author only when the viewer's privacy allows them`() = runBlocking<Unit> {
        val id = alice.postText("who saw this")
        net.deliverAll()

        assertTrue(bob.stories.markViewed(id))
        assertFalse("a second view is not re-sent", bob.stories.markViewed(id))
        carol.storyViewReceipts = false
        assertTrue(carol.stories.markViewed(id))
        dave.stories.markViewed(id, reaction = "🔥")
        net.deliverAll()

        val views = alice.stories.observeViews(id).first().associateBy { it.viewerUserId }
        assertEquals(setOf(bob.userId, dave.userId), views.keys)
        assertEquals("🔥", views.getValue(dave.userId).reactionEmoji)
        assertEquals(2, alice.db.storyDao().get(id)?.viewCount)
        assertEquals(2, alicePhone.db.storyDao().get(id)?.viewCount)
        assertNotNull(carol.db.storyDao().get(id)?.seenAt)
    }

    @Test
    fun `deletion removes the story from every viewer`() = runBlocking<Unit> {
        val id = alice.postText("oops")
        net.deliverAll()
        assertNotNull(bob.db.storyDao().get(id))
        alice.stories.delete(id)
        net.deliverAll()
        assertNull(alice.db.storyDao().get(id))
        assertNull(bob.db.storyDao().get(id))
        assertNull(alicePhone.db.storyDao().get(id))
    }

    @Test
    fun `a story deleted while its media uploads is neither restored nor sent`() = runBlocking<Unit> {
        val main = Files.createTempFile("story", ".webp").toFile().apply { writeBytes(ByteArray(100) { 1 }) }
        net.media.online = false
        val id = alice.stories.post(StoryDraft(StoryAudience.ALL_CONTACTS, media = StoryDraftMedia(main, null, "image/webp", 10, 10, null)))
        net.media.online = true
        net.media.beforeUpload = { alice.stories.delete(id) }

        alice.stories.publish(id)
        net.deliverAll()

        assertNull(alice.db.storyDao().get(id))
        assertNull(bob.db.storyDao().get(id))
    }

    @Test
    fun `blocking an author hides the stories already received and unblocking brings them back`() = runBlocking<Unit> {
        alice.postText("before the block")
        net.deliverAll()
        assertEquals(1, bob.stories.observeAuthors().first().size)

        bob.db.userDao().setBlocked(alice.userId, true, net.now())
        assertTrue(bob.stories.observeAuthors().first().isEmpty())
        assertTrue(bob.stories.observeStories(alice.userId).first().isEmpty())

        bob.db.userDao().setBlocked(alice.userId, false, net.now())
        assertEquals(1, bob.stories.observeStories(alice.userId).first().size)
    }

    @Test
    fun `a reaction reaches the author even when view receipts are off`() = runBlocking<Unit> {
        val id = alice.postText("react to me")
        net.deliverAll()
        carol.storyViewReceipts = false
        carol.stories.markViewed(id)
        carol.stories.markViewed(id, reaction = "👏")
        net.deliverAll()

        assertEquals("👏", alice.stories.observeViews(id).first().single { it.viewerUserId == carol.userId }.reactionEmoji)
    }

    @Test
    fun `stories expire after 24 hours and late deliveries of expired stories are dropped`() = runBlocking<Unit> {
        val main = Files.createTempFile("story", ".webp").toFile().apply { writeBytes(ByteArray(64) { 2 }) }
        val live = alice.stories.post(StoryDraft(StoryAudience.ALL_CONTACTS, media = StoryDraftMedia(main, null, "image/webp", 8, 8, null)))
        net.deliverAll()
        bob.stories.fetchMedia(live, preview = false)
        val file = File(requireNotNull(bob.db.storyDao().get(live)?.localPath))
        assertTrue(file.isFile)
        assertEquals(net.now().plusSeconds(StoryRules.TTL_SECONDS.toLong()), bob.stories.nextExpiry())

        // Posted, then the viewers stay offline beyond the lifetime: nothing is stored when it finally arrives.
        val late = alice.postText("stale")
        alice.outbox.drain()
        net.clock.advanceBy(StoryRules.TTL_MILLIS + 1)
        net.deliverAll()
        assertNull(carol.db.storyDao().get(late))

        assertEquals(1, bob.stories.sweep())
        assertNull(bob.db.storyDao().get(live))
        assertFalse(file.exists())
    }

    @Test
    fun `stories from blocked users, non-contacts or a forged author are refused`() = runBlocking<Unit> {
        carol.db.userDao().setBlocked(alice.userId, true, net.now())
        val id = alice.postText("hello")
        net.deliverAll()
        assertNull(carol.db.storyDao().get(id))
        assertNotNull(bob.db.storyDao().get(id))

        // Dave forges a story "by alice" under his own distribution: the author does not match the sender.
        val forged = dave.ulids.next()
        val frame = content {
            story = storyFrame {
                storyId = forged.toByteString()
                author = Ulid.parse(alice.userId).toByteString()
                createdAt = net.clock.nowMillis()
                ttlS = StoryRules.TTL_SECONDS
                content = storyContent { text = "fake" }
            }
        }
        dave.sendStoryContent(frame, listOf(bob.userId))
        net.deliverAll()
        assertNull(bob.db.storyDao().get(forged))
    }

    private suspend fun Device.sendStoryContent(content: Content, recipients: List<String>) {
        outbox.enqueue(
            outbox.newOperation(
                kind = OutboxKind.STORY,
                chatId = null,
                targetMessageId = null,
                recipients = recipients,
                content = content.toByteArray(),
                senderKeyDistribution = storyDistributions.distribution(StoryAudience.ALL_CONTACTS),
                expiresAt = Instant.ofEpochMilli(net.clock.nowMillis() + StoryRules.TTL_MILLIS),
            ),
        )
    }
}
