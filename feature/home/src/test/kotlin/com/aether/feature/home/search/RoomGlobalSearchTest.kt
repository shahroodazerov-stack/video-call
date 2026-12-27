package com.aether.feature.home.search

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherDatabaseBuilder
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.TransferState
import com.aether.core.database.search.MessageSearchEngine
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 088 — people, groups and message hits with highlights, chip filters, chat scope and Vault exclusion. */
@RunWith(RobolectricTestRunner::class)
class RoomGlobalSearchTest {
    private val clock = FakeClock(Instant.parse("2026-12-17T15:00:00Z").toEpochMilli())
    private val ids = UlidGenerator(clock)
    private val db: AetherDatabase = AetherDatabaseBuilder.build(
        ApplicationProvider.getApplicationContext<Context>(),
        FrameworkSQLiteOpenHelperFactory(),
        name = null,
        clock = clock,
    ) { allowMainThreadQueries() }
    private val search = RoomGlobalSearch(
        MessageSearchEngine(db),
        db.messageSearchDao(),
        db.chatDao(),
        db.userDao(),
        SingleAetherDispatchers(Dispatchers.Unconfined),
    )
    private fun now() = Instant.ofEpochMilli(clock.nowMillis())

    private lateinit var adaChat: ChatEntity
    private lateinit var team: ChatEntity
    private lateinit var vault: ChatEntity

    @After
    fun tearDown() = db.close()

    private suspend fun chat(type: ChatType, peer: String? = null, title: String? = null) =
        ChatEntity(id = ids.next(), type = type, peerUserId = peer, title = title, createdAt = now(), updatedAt = now())
            .also { db.chatDao().insert(it) }

    private suspend fun message(chat: ChatEntity, body: String?, type: MessageType = MessageType.TEXT, sender: String = "ada") =
        MessageEntity(
            id = ids.next(),
            chatId = chat.id,
            senderUserId = sender,
            isOutgoing = sender == "me",
            type = type,
            body = body,
            status = if (sender == "me") MessageStatus.SENT else MessageStatus.RECEIVED,
            timestamp = now(),
        ).also {
            clock.advanceBy(1_000)
            db.messageDao().insert(it)
        }

    private suspend fun seed() {
        db.userDao().upsertAll(
            listOf(
                UserEntity(id = "me", displayName = "Me", isSelf = true, createdAt = now(), updatedAt = now()),
                UserEntity(
                    id = "ada",
                    displayName = "Ada Lovelace",
                    username = "ada",
                    isContact = true,
                    createdAt = now(),
                    updatedAt = now(),
                ),
                UserEntity(id = "adam", displayName = "Adam", isContact = true, createdAt = now(), updatedAt = now()),
            ),
        )
        adaChat = chat(ChatType.DIRECT, peer = "ada")
        team = chat(ChatType.GROUP, title = "Analytical Engine team")
        vault = chat(ChatType.GROUP, title = "Analytical secrets")
        db.chatDao().setLocked(vault.id, true, now(), hlc = 1)
    }

    @Test
    fun textFindsPeopleGroupsAndHighlightedMessagesButNeverTheVault() = runBlocking {
        seed()
        val hello = message(adaChat, "The analytical engine weaves algebraic patterns")
        message(vault, "analytical vault secret")
        message(team, "Lunch?", sender = "me")

        val results = search.search(SearchRequest("analyt", null, null))
        assertEquals(listOf(team.id.toString()), results.chats.map { it.chatId })
        assertEquals(listOf(hello.id.toString()), results.messages.map { it.id })
        val hit = results.messages.single()
        assertEquals("Ada Lovelace", hit.chatTitle)
        assertEquals("Ada Lovelace", hit.sender)
        assertEquals("analytical", hit.text.substring(hit.matches.single()))

        val people = search.search(SearchRequest("ada", null, null)).people
        assertEquals(listOf("ada", "adam"), people.map { it.userId })
        assertEquals(adaChat.id.toString(), people.first().chatId)
        assertNull(people.last().chatId)
        assertEquals(listOf("ada"), search.search(SearchRequest("@ad", null, null)).people.map { it.userId }.take(1))
        assertTrue(search.search(SearchRequest("   ", null, null)).messages.isEmpty())
    }

    @Test
    fun chipsNarrowHitsAndBrowseWithoutText() = runBlocking {
        seed()
        val photo = message(adaChat, "sunset photo caption", MessageType.IMAGE)
        val text = message(adaChat, "sunset tonight?")
        val link = message(team, "sunset times https://sun.example/today")
        db.messageDao().upsertLinkPreview(
            LinkPreviewEntity(link.id, "https://sun.example/today", title = "Sunset table", fetchedAt = now()),
        )
        val doc = message(team, null, MessageType.DOCUMENT)
        db.attachmentDao().upsert(
            AttachmentEntity(
                id = ids.next(),
                messageId = doc.id,
                kind = AttachmentKind.DOCUMENT,
                mimeType = "application/pdf",
                fileName = "Sunset schedule.pdf",
                sizeBytes = 1_000,
                transferState = TransferState.DOWNLOADED,
                createdAt = now(),
                updatedAt = now(),
            ),
        )
        val voice = message(adaChat, null, MessageType.VOICE_NOTE)

        fun ids(results: SearchResults) = results.messages.map { it.id }.toSet()
        assertEquals(setOf(photo.id.toString()), ids(search.search(SearchRequest("sunset", SearchFilter.Photos, null))))
        assertEquals(setOf(link.id.toString()), ids(search.search(SearchRequest("sunset", SearchFilter.Links, null))))
        assertEquals(setOf(doc.id.toString()), ids(search.search(SearchRequest("schedule", SearchFilter.Documents, null))))
        assertEquals(setOf(voice.id.toString()), ids(search.search(SearchRequest("", SearchFilter.Audio, null))))
        assertEquals(setOf(link.id.toString()), ids(search.search(SearchRequest("", SearchFilter.Links, null))))
        assertTrue(search.search(SearchRequest("sunset", SearchFilter.Photos, null)).people.isEmpty())

        db.openHelper.writableDatabase.execSQL(
            "UPDATE chats SET unread_count = 1, last_read_at = ${photo.timestamp.toEpochMilli()} WHERE id = '${adaChat.id}'",
        )
        assertEquals(setOf(text.id.toString()), ids(search.search(SearchRequest("sunset", SearchFilter.Unread, null))))
        assertEquals(setOf(text.id.toString(), voice.id.toString()), ids(search.search(SearchRequest("", SearchFilter.Unread, null))))
    }

    @Test
    fun namesMatchFromAnyWordIgnoringCaseAndAccentsInEveryScript() = runBlocking {
        seed()
        db.userDao().upsertAll(
            listOf(
                UserEntity(id = "ivan", displayName = "Иван Петров", createdAt = now(), updatedAt = now()),
                UserEntity(id = "zoe", displayName = "Zoë Ångström", createdAt = now(), updatedAt = now()),
            ),
        )
        val club = chat(ChatType.GROUP, title = "Клуб Чтения")

        suspend fun people(text: String) = search.search(SearchRequest(text, null, null)).people.map { it.userId }
        assertEquals(listOf("ada"), people("lovel"))
        assertEquals(listOf("ivan"), people("петр"))
        assertEquals(listOf("zoe"), people("angstrom"))
        assertEquals(listOf("zoe"), people("ZOE ang"))
        assertTrue(people("velace").isEmpty())
        assertEquals(listOf(club.id.toString()), search.search(SearchRequest("чтен", null, null)).chats.map { it.chatId })
    }

    @Test
    fun aScopedSearchStaysInsideItsChat() = runBlocking {
        seed()
        message(adaChat, "kettle on")
        val inTeam = message(team, "kettle broke", sender = "me")
        val scoped = search.search(SearchRequest("kettle", null, team.id.toString()))
        assertEquals(listOf(inTeam.id.toString()), scoped.messages.map { it.id })
        assertNull("own messages have no sender label", scoped.messages.single().sender)
        assertTrue("scoped searches skip the directory", scoped.people.isEmpty() && scoped.chats.isEmpty())
        assertEquals("Analytical Engine team", search.scopeTitle(team.id.toString()))
        assertEquals("Ada Lovelace", search.scopeTitle(adaChat.id.toString()))
        assertNull("the vault is never named", search.scopeTitle(vault.id.toString()))
        assertNull(search.scopeTitle(Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD").toString()))
    }
}
