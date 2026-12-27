package com.aether.core.sync.selfsync

import com.aether.core.common.id.Ulid
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.ChatFolderEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.relation.MessageBundle
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.inbound.ContentApplier
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Phase 166 — two linked devices of the same account: everything device A's repositories queue as `SelfSync` is
 * replayed (as decrypted `Content` from A's own account) into device B's database through the real inbound applier.
 * B files the same 1:1 chat under a different local id, so every op must travel by peer, not by chat id.
 */
@RunWith(RobolectricTestRunner::class)
class SelfSyncTest {
    private val a = ChatHarness()
    private val b: AetherDatabase = inMemoryDatabase(a.clock)
    private val bHlc = HybridLogicalClock(a.clock)
    private val delivered = mutableSetOf<Ulid>()
    private val shredded = mutableListOf<String>()
    private lateinit var chatA: ChatEntity
    private lateinit var chatB: ChatEntity

    private val applier = ContentApplier(
        b.chatDao(),
        b.userDao(),
        b.messageDao(),
        selfSync = SelfSyncApplier(
            b.chatDao(),
            ChatRefs(b.chatDao(), b.groupDao()),
            b.messageDao(),
            b.starDao(),
            b.draftDao(),
            b.folderDao(),
            bHlc,
            SyncedBlockList(TestTransactions(b), bHlc, a.outbox, b.userDao(), b.dbMetaDao()),
        ) { shredded += it },
        selfUserId = { Fixtures.SELF },
    )

    @Before
    fun setUp() = runBlocking {
        chatA = a.fx.seedChat(a.db)
        b.userDao().upsertAll(listOf(a.fx.user(Fixtures.SELF), a.fx.user(Fixtures.PEER)))
        chatB = a.fx.chat().also { b.chatDao().insert(it) }
        check(chatA.id != chatB.id)
    }

    @After
    fun tearDown() {
        a.close()
        b.close()
    }

    /** One incoming message from the peer, stored on both devices under each device's own chat id. */
    private suspend fun incoming(text: String): Ulid {
        a.clock.advanceBy(1_000)
        val id = a.fx.ulids.next()
        listOf(a.db to chatA.id, b to chatB.id).forEach { (db, chat) ->
            val message = MessageEntity(
                id = id,
                chatId = chat,
                senderUserId = Fixtures.PEER,
                isOutgoing = false,
                type = MessageType.TEXT,
                body = text,
                status = MessageStatus.RECEIVED,
                timestamp = a.fx.now(),
            )
            db.messageDao().insertIncoming(MessageBundle(message), countAsUnread = true, mentionsSelf = false)
        }
        return id
    }

    private fun opened(id: Ulid, payload: OutboxPayload.Envelope, sender: String = Fixtures.SELF) = Opened.Decrypted(
        encryptedMessage {
            this.id = id.toByteString()
            serverTs = a.clock.nowMillis()
        },
        sender,
        2,
        Content.parseFrom(payload.content),
    )

    private suspend fun pending() = a.db.outboxDao().ready(Instant.parse("9999-01-01T00:00:00Z"), Int.MAX_VALUE)
        .filter { it.kind == OutboxKind.SELF_SYNC && it.id !in delivered }

    /** Delivers A's not-yet-delivered self-sync rows to B; returns how many changed B. */
    private suspend fun deliver(): Int {
        val rows = pending()
        val items = rows.map { row ->
            val payload = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope
            assertTrue("self-sync goes to the user's own devices only", payload.recipients.isEmpty() && payload.selfSync)
            opened(row.id, payload)
        }
        delivered += rows.map { it.id }
        return TestTransactions(b).invoke {
            applier.order(items).count { applier.apply(it, Instant.ofEpochMilli(a.clock.nowMillis())) }
        }
    }

    private suspend fun bChat() = b.chatDao().get(chatB.id)!!

    @Test
    fun blockingAndUnblockingFollowTheUserAndAnOlderChangeNeverWins(): Unit = runBlocking {
        a.db.userDao().upsert(a.fx.user(Fixtures.PEER))
        a.clock.advanceBy(1_000)
        a.chats.setBlocked(Fixtures.PEER, true)
        val block = pending().single()
        assertEquals(1, deliver())
        assertTrue(b.userDao().get(Fixtures.PEER)!!.isBlocked)

        a.clock.advanceBy(1_000)
        a.chats.setBlocked(Fixtures.PEER, false)
        assertEquals(1, deliver())
        assertFalse(b.userDao().get(Fixtures.PEER)!!.isBlocked)

        // The block is delivered again, after the unblock that replaced it.
        delivered -= block.id
        assertEquals(0, deliver())
        assertFalse(b.userDao().get(Fixtures.PEER)!!.isBlocked)
    }

    @Test
    fun readPositionMovesForwardOnlyAndKeepsNewerMessagesUnread(): Unit = runBlocking {
        incoming("one")
        val second = incoming("two")
        assertEquals(2, bChat().unreadCount)
        a.chats.markRead(chatA.id, second, emptyMap())
        val third = incoming("three") // reached B before A's read position did
        assertEquals(1, deliver())
        assertEquals(second, bChat().lastReadMessageId)
        assertEquals("only what A had read is read on B", 1, bChat().unreadCount)

        a.chats.markRead(chatA.id, third, emptyMap())
        val newer = pending().single()
        assertEquals(1, deliver())
        assertEquals(0, bChat().unreadCount)

        // A replayed older position never moves the marker back.
        delivered.clear()
        val replay = pending()
        assertTrue(replay.any { it.id == newer.id })
        assertEquals(0, deliver())
        assertEquals(third, bChat().lastReadMessageId)
    }

    @Test
    fun chatStateConvergesLastWriterWins(): Unit = runBlocking {
        val pinnedAt = a.fx.now()
        a.accountState.updateChat(chatA.id, ChatStateChange.Pin(pinnedAt))
        a.accountState.updateChat(chatA.id, ChatStateChange.Archive(true))
        val pin = pending().first()
        val archive = pending().last()
        delivered += archive.id // hold the archive back
        assertEquals(1, deliver())
        assertEquals(pinnedAt, bChat().pinnedAt)
        assertFalse(bChat().isArchived)

        // B mutes later than A archived: A's delayed archive is older, so B's state wins.
        a.clock.advanceBy(5_000)
        val muteUntil = a.fx.now().plusSeconds(3_600)
        b.chatDao().setMuted(chatB.id, muteUntil, notifyOnMentions = true, at = a.fx.now(), hlc = bHlc.now())
        delivered -= archive.id
        assertEquals(0, deliver())
        assertFalse(bChat().isArchived)
        assertEquals(muteUntil, bChat().mutedUntil)

        // A later change from A wins again and carries A's whole state.
        a.clock.advanceBy(5_000)
        a.accountState.updateChat(chatA.id, ChatStateChange.MarkUnread(true))
        assertEquals(1, deliver())
        val state = bChat()
        assertTrue(state.isMarkedUnread)
        assertTrue(state.isArchived)
        assertNull("A never muted", state.mutedUntil)
        assertEquals(pinnedAt, state.pinnedAt)
        assertTrue(pin.id in delivered)
    }

    @Test
    fun starsDraftsAndFoldersFollowTheUser(): Unit = runBlocking {
        val message = incoming("keep this")
        a.messages.setStarred(listOf(message), starred = true)
        a.chats.saveDraft(chatA.id, "half-written thought", message)
        a.chats.saveDraft(chatA.id, "half-written thought", message) // unchanged: nothing new to sync
        val folder = ChatFolderEntity(
            id = a.fx.ulids.next(),
            name = "Work",
            emoji = "💼",
            position = 0,
            createdAt = a.fx.now(),
            updatedAt = a.fx.now(),
        )
        a.accountState.saveFolder(folder.copy(includeRules = 4))
        assertEquals(3, pending().size)
        assertEquals(3, deliver())
        assertNotNull(b.starDao().getStar(message))
        val draft = b.draftDao().get(chatB.id)!!
        assertEquals("half-written thought", draft.text)
        assertEquals(message, draft.replyToMessageId)
        val mirrored = b.folderDao().get(folder.id)!!
        assertEquals("Work", mirrored.name)
        assertEquals("💼", mirrored.emoji)
        assertEquals(4, mirrored.includeRules)

        a.clock.advanceBy(1_000)
        a.messages.setStarred(listOf(message), starred = false)
        a.chats.saveDraft(chatA.id, "", null)
        a.accountState.deleteFolder(folder.id)
        assertEquals(3, deliver())
        assertNull(b.starDao().getStar(message))
        assertNull(b.draftDao().get(chatB.id))
        assertNull(b.folderDao().get(folder.id))
    }

    @Test
    fun deleteForMeRemovesTheMessageAndItsMediaOnEveryDevice(): Unit = runBlocking {
        val keep = incoming("keep")
        val gone = incoming("gone")
        a.messages.deleteForMe(listOf(gone))
        assertEquals(1, deliver())
        assertNull(b.messageDao().get(gone))
        assertNotNull(b.messageDao().get(keep))
        assertTrue("no attachments, nothing to shred", shredded.isEmpty())
    }

    @Test
    fun selfSyncFromAnyoneElseOrForUnknownChatsIsIgnored(): Unit = runBlocking {
        a.accountState.updateChat(chatA.id, ChatStateChange.Archive(true))
        val row = pending().single()
        val payload = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope
        val forged = opened(row.id, payload, sender = Fixtures.PEER)
        assertFalse(TestTransactions(b).invoke { applier.apply(forged, Instant.ofEpochMilli(a.clock.nowMillis())) })
        assertFalse(bChat().isArchived)
        assertNull("a self-sync envelope never creates a chat", b.chatDao().findDirectChat(Fixtures.SELF))

        // A chat this device keeps in its vault is never touched by another device's state.
        b.chatDao().upsert(bChat().copy(isLocked = true))
        assertEquals(0, deliver())
        assertFalse(bChat().isArchived)
    }
}
