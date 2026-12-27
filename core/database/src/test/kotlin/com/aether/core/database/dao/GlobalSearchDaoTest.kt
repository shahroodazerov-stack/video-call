package com.aether.core.database.dao

import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 088 — the non-FTS legs of global search: browse by type, links, documents, unread, titles, vault exclusion. */
@RunWith(RobolectricTestRunner::class)
class GlobalSearchDaoTest {
    private val data = TestData()
    private val db = TestDatabases.inMemory(data.clock)
    private val search = db.messageSearchDao()
    private val chats = db.chatDao()
    private val messages = db.messageDao()

    @After
    fun tearDown() = db.close()

    private suspend fun message(
        chat: com.aether.core.database.entity.ChatEntity,
        body: String?,
        type: MessageType = MessageType.TEXT,
        outgoing: Boolean = false,
    ) =
        data.message(chat.id, body, timestamp = data.now(), type = type, outgoing = outgoing).also {
            data.clock.advanceBy(1_000)
            messages.insert(it)
        }

    @Test
    fun browseFiltersByTypeUnreadAndNeverShowsTheVault() = runTest {
        val open = data.chat(type = ChatType.GROUP).also { chats.insert(it) }
        val vault = data.chat(type = ChatType.GROUP).also { chats.insert(it) }
        chats.setLocked(vault.id, true, data.now(), hlc = 1)
        val photo = message(open, "beach", MessageType.IMAGE)
        val old = message(open, "hello")
        val video = message(open, null, MessageType.VIDEO)
        message(vault, "secret", MessageType.IMAGE)

        val photos = search.browse(
            listOf(MessageType.IMAGE, MessageType.ALBUM),
            anyType = false,
            unreadOnly = false,
            chatId = null,
            limit = 10,
        )
        assertEquals(listOf(photo.id), photos.map { it.messageId })
        assertEquals("beach", photos.single().snippet)
        assertEquals(listOf(video.id, old.id, photo.id), search.browse(emptyList(), true, false, null, 10).map { it.messageId })

        db.openHelper.writableDatabase.execSQL("UPDATE chats SET unread_count = 1, last_read_at = ${old.timestamp.toEpochMilli()}")
        val mine = message(open, "sent by me", outgoing = true)
        assertEquals(listOf(video.id), search.browse(emptyList(), true, unreadOnly = true, chatId = null, limit = 10).map { it.messageId })
        assertEquals(listOf(video.id), search.unreadAmong(listOf(photo.id, old.id, video.id, mine.id)))
    }

    @Test
    fun linksAndDocumentsMatchTheirOwnFields() = runTest {
        val chat = data.chat().also { chats.insert(it) }
        val linked = message(chat, "look https://example.org/specs")
        messages.upsertLinkPreview(
            LinkPreviewEntity(linked.id, "https://example.org/specs", title = "Aether specs", fetchedAt = data.now()),
        )
        val plainUrl = message(chat, "see www.kotlinlang.org")
        val text = message(chat, "no link here")
        val doc = message(chat, null, MessageType.DOCUMENT)
        db.attachmentDao().upsert(
            data.attachment(doc.id).copy(kind = AttachmentKind.DOCUMENT, mimeType = "application/pdf", fileName = "Quarterly report.pdf"),
        )

        assertEquals(listOf(linked.id), search.searchLinks("%specs%", null, 10).map { it.messageId })
        assertEquals("Aether specs", search.searchLinks(null, null, 10).single().snippet)
        assertEquals(setOf(linked.id, plainUrl.id), search.withLinksAmong(listOf(linked.id, plainUrl.id, text.id)).toSet())
        assertEquals(listOf(doc.id), search.searchDocuments("%report%", null, 10).map { it.messageId })
        assertEquals(emptyList<Any>(), search.searchDocuments("%invoice%", null, 10))
    }

    @Test
    fun titleSearchOffersGroupsAndChannelsOutsideTheVault() = runTest {
        val team = data.chat(type = ChatType.GROUP).copy(title = "Rust Study Group").also { chats.insert(it) }
        val news = data.chat(type = ChatType.CHANNEL).copy(title = "Studio news").also { chats.insert(it) }
        val hidden = data.chat(type = ChatType.GROUP).copy(title = "Study vault").also { chats.insert(it) }
        chats.setLocked(hidden.id, true, data.now(), hlc = 1)
        db.userDao().upsert(data.user("x"))
        chats.insert(data.chat(peer = "x").copy(title = "Study direct"))

        assertEquals(setOf(team.id, news.id), chats.searchableByTitle().map { it.id }.toSet())
        assertEquals(listOf(hidden.id), chats.lockedIds())
    }
}
