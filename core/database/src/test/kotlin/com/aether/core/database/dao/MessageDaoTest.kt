package com.aether.core.database.dao

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.testing.TestPager
import app.cash.turbine.test
import com.aether.core.common.id.Ulid
import com.aether.core.database.AetherDatabase
import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.entity.StarredMessageEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.relation.MessageBundle
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.database.search.MessageSearchEngine
import com.aether.core.database.search.MessageSearchQuery
import java.time.Duration
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MessageDaoTest {
    private val data = TestData()
    private val db: AetherDatabase = TestDatabases.inMemory(data.clock)
    private val messages = db.messageDao()
    private val chats = db.chatDao()
    private val chatId: Ulid = data.ulid()

    @After
    fun tearDown() = db.close()

    private suspend fun seedChat() {
        db.userDao().upsert(data.user("alice", "Alice"))
        chats.insert(data.chat(peer = "alice", id = chatId))
    }

    private suspend fun receive(body: String, mentionsSelf: Boolean = false, threadRoot: Ulid? = null): Ulid {
        data.clock.advanceBy(1_000)
        val message = data.message(chatId, body).copy(threadRootId = threadRoot)
        assertTrue(messages.insertIncoming(MessageBundle(message), countAsUnread = true, mentionsSelf = mentionsSelf))
        return message.id
    }

    private suspend fun page(source: PagingSource<Int, MessageWithRelations>, size: Int): List<MessageWithRelations> {
        val result = TestPager(PagingConfig(pageSize = size, initialLoadSize = size, enablePlaceholders = false), source).refresh()
        return (result as PagingSource.LoadResult.Page).data
    }

    @Test
    fun incomingMessagesUpdateChatSummaryAndCountersAndIgnoreDuplicates() = runTest {
        seedChat()
        receive("hi")
        val second = receive("@me look", mentionsSelf = true)

        val duplicate = messages.get(second)!!
        assertFalse(messages.insertIncoming(MessageBundle(duplicate.copy(localId = 0)), countAsUnread = true, mentionsSelf = true))

        val chat = chats.get(chatId)!!
        assertEquals(second, chat.lastMessageId)
        assertEquals(2, chat.unreadCount)
        assertEquals(1, chat.unreadMentionCount)
    }

    @Test
    fun deletingTheLastMessageFallsBackToThePreviousOneAndLowersUnread() = runTest {
        seedChat()
        val first = receive("first")
        val second = receive("@me second", mentionsSelf = true)

        messages.deleteForMe(listOf(second))

        val chat = chats.get(chatId)!!
        assertEquals(first, chat.lastMessageId)
        assertEquals(messages.get(first)!!.timestamp, chat.lastMessageAt)
        assertEquals(1, chat.unreadCount)
        assertEquals(1, chat.unreadMentionCount)

        messages.deleteForMe(listOf(first))

        val emptied = chats.get(chatId)!!
        assertNull(emptied.lastMessageId)
        assertNotNull(emptied.lastMessageAt)
        assertEquals(0, emptied.unreadCount)
        assertEquals(0, emptied.unreadMentionCount)
    }

    @Test
    fun deletingAReadMessageLeavesUnreadAndPreviewAlone() = runTest {
        seedChat()
        val read = receive("read")
        chats.markRead(chatId, read, data.now(), 1)
        val unread = receive("unread")

        messages.deleteForMe(listOf(read))

        val chat = chats.get(chatId)!!
        assertEquals(unread, chat.lastMessageId)
        assertEquals(1, chat.unreadCount)
    }

    @Test
    fun expiryOfTheLastMessageRepairsTheChatSummary() = runTest {
        seedChat()
        val stays = receive("stays")
        data.clock.advanceBy(1_000)
        val gone = data.message(chatId, "gone").copy(expiresAt = data.now())
        messages.insertIncoming(MessageBundle(gone), countAsUnread = true, mentionsSelf = false)

        assertEquals(1, messages.purgeExpired(data.now().plusSeconds(1)).deletedMessages)

        val chat = chats.get(chatId)!!
        assertEquals(stays, chat.lastMessageId)
        assertEquals(1, chat.unreadCount)
    }

    @Test
    fun timelinePagesNewestFirstWithAllRelationsResolved() = runTest {
        seedChat()
        val first = receive("first")
        val reply = data.message(chatId, "reply with photo").copy(replyToMessageId = first)
        data.clock.advanceBy(1_000)
        messages.insertBundle(
            MessageBundle(
                message = reply,
                attachments = listOf(data.attachment(reply.id, position = 1), data.attachment(reply.id, position = 0)),
                mentions = listOf(MentionEntity(reply.id, "alice", 0, 5)),
                linkPreview = LinkPreviewEntity(reply.id, "https://example.org", title = "Example", fetchedAt = data.now()),
            ),
        )
        db.reactionDao().upsert(ReactionEntity(reply.id, "bob", "🔥", data.now()))
        db.starDao().star(StarredMessageEntity(reply.id, data.now()))
        val pollMessage = data.message(chatId, null, type = MessageType.POLL)
        data.clock.advanceBy(1_000)
        messages.insert(pollMessage)
        val pollId = data.ulid()
        db.pollDao().create(PollEntity(pollId, pollMessage.id, "Lunch?", createdAt = data.now()), listOf("Yes", "No"))
        db.pollDao().castVote(pollId, "bob", setOf(1), data.now(), hlc = 1, pending = false)
        receive("thread reply", threadRoot = first) // must not appear in the main timeline

        val items = page(messages.pagingSource(chatId), size = 10)

        assertEquals(listOf(pollMessage.id, reply.id, first), items.map { it.message.id })
        val replyItem = items[1]
        assertEquals("Alice", replyItem.sender?.displayName)
        assertEquals(listOf(0, 1), replyItem.orderedAttachments.map { it.position })
        assertEquals(first, replyItem.replyTo?.id)
        assertEquals("🔥", replyItem.reactions.single().emoji)
        assertEquals("Example", replyItem.linkPreview?.title)
        assertEquals("alice", replyItem.mentions.single().userId)
        assertTrue(replyItem.isStarred)
        assertEquals(mapOf(0 to 0, 1 to 1), items[0].poll?.tally)
        assertEquals(1, messages.get(first)!!.threadReplyCount)
    }

    @Test
    fun relationsAreLoadedWithAConstantNumberOfQueriesPerPage() = runTest {
        val statements = mutableListOf<String>()
        val counted = TestDatabases.inMemoryWithQueryLog(data.clock) { statements += it }
        try {
            counted.userDao().upsert(data.user("alice"))
            counted.chatDao().insert(data.chat(peer = "alice", id = chatId))
            repeat(60) { i ->
                data.clock.advanceBy(10)
                val m = data.message(chatId, "message $i")
                counted.messageDao().insertBundle(MessageBundle(m, attachments = listOf(data.attachment(m.id))))
            }
            fun selects() = statements.count { it.trimStart().startsWith("SELECT", ignoreCase = true) }

            page(counted.messageDao().pagingSource(chatId), size = 5) // warm-up: one-time invalidation tracker setup
            statements.clear()
            page(counted.messageDao().pagingSource(chatId), size = 10)
            val smallPage = selects()
            statements.clear()
            page(counted.messageDao().pagingSource(chatId), size = 50)
            val largePage = selects()

            assertEquals("query count must not grow with page size (no N+1)", smallPage, largePage)
            assertTrue("expected a bounded number of relation queries, got $largePage", largePage <= 20)
        } finally {
            counted.close()
        }
    }

    @Test
    fun timelinePositionAndUnreadDividerOffsets() = runTest {
        seedChat()
        val ids = (1..5).map { receive("m$it") }
        assertEquals(0, messages.timelinePositionOf(ids[4]))
        assertEquals(4, messages.timelinePositionOf(ids[0]))
        val thirdAt = messages.get(ids[2])!!.timestamp
        assertEquals(2, messages.countNewerThan(chatId, thirdAt))
    }

    @Test
    fun deliveryStatusOnlyMovesForward() = runTest {
        seedChat()
        val out = data.message(chatId, "sent", outgoing = true).copy(status = MessageStatus.QUEUED)
        messages.insert(out)
        assertEquals(1, messages.advanceDeliveryStatus(out.id, MessageStatus.READ))
        assertEquals(0, messages.advanceDeliveryStatus(out.id, MessageStatus.DELIVERED))
        assertEquals(MessageStatus.READ, messages.get(out.id)!!.status)
    }

    @Test
    fun editsKeepHistoryAndRejectStaleVersions() = runTest {
        seedChat()
        val id = receive("draft one")
        assertTrue(messages.applyEdit(id, "draft two", data.now(), hlc = 10))
        assertFalse(messages.applyEdit(id, "stale", data.now(), hlc = 5))
        assertTrue(messages.applyEdit(id, "draft three", data.now(), hlc = 11))

        val current = messages.get(id)!!
        assertEquals("draft three", current.body)
        assertEquals(2, current.editVersion)
        messages.observeEditHistory(id).test {
            assertEquals(listOf("draft two", "draft one"), awaitItem().map { it.previousBody })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun attachmentsKnowWhetherTheyArrivedInAMessageRequest() = runTest {
        seedChat()
        val m = data.message(chatId, "photo")
        val attachment = data.attachment(m.id)
        messages.insertBundle(MessageBundle(m, attachments = listOf(attachment)))
        assertFalse(db.attachmentDao().isInRequest(attachment.id))

        db.userDao().upsert(data.user("mallory", "Mallory"))
        val requestId = data.ulid()
        chats.insert(data.chat(peer = "mallory", id = requestId).copy(isRequest = true))
        val spam = data.message(requestId, "free money")
        val bait = data.attachment(spam.id)
        messages.insertBundle(MessageBundle(spam, attachments = listOf(bait)))
        assertTrue(db.attachmentDao().isInRequest(bait.id))

        chats.acceptRequest(requestId, data.now())
        assertFalse(db.attachmentDao().isInRequest(bait.id))
    }

    @Test
    fun revokeLeavesAContentFreeTombstoneAndReturnsFilesToShred() = runTest {
        seedChat()
        val m = data.message(chatId, "top secret")
        messages.insertBundle(MessageBundle(m, attachments = listOf(data.attachment(m.id, localPath = "/files/a.webp"))))
        db.reactionDao().upsert(ReactionEntity(m.id, "bob", "😮", data.now()))

        val purge = messages.revoke(m.id, data.now(), hlc = 3)

        assertEquals(listOf("/files/a.webp"), purge.localFiles)
        val tombstone = messages.getWithRelations(m.id)!!
        assertTrue(tombstone.message.isRevoked)
        assertNull(tombstone.message.body)
        assertTrue(tombstone.attachments.isEmpty())
        assertTrue(tombstone.reactions.isEmpty())
        assertFalse(messages.applyEdit(m.id, "resurrect", data.now(), hlc = 99))
        assertTrue(MessageSearchEngine(db).search(MessageSearchQuery("secret")).isEmpty())
    }

    @Test
    fun viewOnceIsWipedOnClose() = runTest {
        seedChat()
        val m = data.message(chatId, "once").copy(isViewOnce = true)
        messages.insertBundle(MessageBundle(m, attachments = listOf(data.attachment(m.id, localPath = "/vo.jpg"))))
        assertEquals(listOf("/vo.jpg"), messages.consumeViewOnce(m.id, data.now()).localFiles)
        assertEquals(emptyList<String>(), messages.consumeViewOnce(m.id, data.now()).localFiles)
        val after = messages.getWithRelations(m.id)!!
        assertNull(after.message.body)
        assertNotNull(after.message.viewedAt)
        assertTrue(after.attachments.isEmpty())
    }

    @Test
    fun disappearingTimersStartOnReadAndSweepPurges() = runTest {
        seedChat()
        val m = data.message(chatId, "poof").copy(expireTimerSeconds = 30)
        messages.insertBundle(MessageBundle(m, attachments = listOf(data.attachment(m.id, localPath = "/p.jpg"))))
        assertNull(messages.nextExpiry())

        assertEquals(1, messages.startDisappearingTimers(chatId, upTo = m.timestamp, now = data.now()))
        assertEquals(data.now().plusSeconds(30), messages.nextExpiry())

        assertEquals(0, messages.purgeExpired(data.now()).deletedMessages)
        data.clock.advanceBy(Duration.ofSeconds(31).toMillis())
        val purge = messages.purgeExpired(data.now())
        assertEquals(1, purge.deletedMessages)
        assertEquals(listOf("/p.jpg"), purge.localFiles)
        assertNull(messages.get(m.id))
    }

    @Test
    fun scheduledMessagesStayOutOfTheTimelineUntilReleased() = runTest {
        seedChat()
        val sendAt = data.now().plusSeconds(3_600)
        val scheduled = data.message(chatId, "later", outgoing = true).copy(status = MessageStatus.SCHEDULED, scheduledAt = sendAt)
        messages.insertOutgoing(MessageBundle(scheduled), data.outbox(chatId, target = scheduled.id).copy(nextAttemptAt = sendAt))

        assertTrue(page(messages.pagingSource(chatId), 10).isEmpty())
        assertNull(chats.get(chatId)!!.lastMessageId)
        assertTrue(messages.dueScheduled(data.now()).isEmpty())

        data.clock.advanceBy(3_600_000)
        assertEquals(listOf(scheduled.id), messages.dueScheduled(data.now()).map { it.id })
        assertTrue(messages.releaseScheduled(scheduled.id, data.now()))
        assertEquals(MessageStatus.QUEUED, messages.get(scheduled.id)!!.status)
        assertEquals(scheduled.id, chats.get(chatId)!!.lastMessageId)
        assertEquals(1, page(messages.pagingSource(chatId), 10).size)
    }

    @Test
    fun outgoingMessageAndOutboxEntryAreWrittenAtomically() = runTest {
        seedChat()
        val m = data.message(chatId, "hello", outgoing = true).copy(status = MessageStatus.QUEUED)
        val entry = data.outbox(chatId, target = m.id)
        assertTrue(messages.insertOutgoing(MessageBundle(m), entry))
        assertEquals(entry.id, db.outboxDao().get(entry.id)?.id)

        // Same idempotency key again: the whole transaction rolls back, the second message is not stored either.
        val again = data.message(chatId, "dup", outgoing = true)
        runCatching { messages.insertOutgoing(MessageBundle(again), entry.copy(id = data.ulid())) }
        assertNull(messages.get(again.id))
    }

    @Test
    fun observedMessageReactsToReactionsAndEdits() = runTest {
        seedChat()
        val id = receive("watch me")
        messages.observe(id).test {
            assertEquals("watch me", awaitItem()?.message?.body)
            db.reactionDao().react(ReactionEntity(id, "bob", "👍", data.now(), hlc = 1), exclusive = true)
            assertEquals(listOf("👍"), awaitItem()?.reactions?.map { it.emoji })
            messages.applyEdit(id, "edited", data.now(), hlc = 2)
            assertEquals("edited", awaitItem()?.message?.body)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun upsertByUlidKeepsTheLocalRowId() = runTest {
        seedChat()
        val id = receive("v1")
        val localId = messages.localIdOf(id)
        messages.upsert(messages.get(id)!!.copy(localId = 0, body = "v2"))
        assertEquals(localId, messages.localIdOf(id))
        assertEquals("v2", messages.get(id)!!.body)
    }

    @Test
    fun deleteForMeRemovesSelection() = runTest {
        seedChat()
        val a = receive("a")
        val b = receive("b")
        assertEquals(2, messages.deleteForMe(listOf(a, b)).deletedMessages)
        assertEquals(0, messages.deleteForMe(emptyList()).deletedMessages)
    }
}
