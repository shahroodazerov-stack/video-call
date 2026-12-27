package com.aether.core.sync.history

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.PollOptionEntity
import com.aether.core.database.entity.PollVoteEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.entity.StarredMessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.sync.groups.GroupAvatarStore
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.function.ThrowingRunnable
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 165 — 90-day E2EE history transfer over the LAN or the relay, with privacy exclusions and tamper checks. */
@RunWith(RobolectricTestRunner::class)
class HistoryTransferServiceTest {
    private val clock = FakeClock(Instant.parse("2026-12-17T15:00:00Z").toEpochMilli())
    private val random = SecureRandom()
    private val identity = IdentityKeyPair.generate(random)
    private val transferId = ByteArray(16) { it.toByte() }
    private val relay = MemoryRelay()
    private val primaryDb = inMemoryDatabase(clock)
    private val companionDb = inMemoryDatabase(clock)
    private val timing = HistoryTiming(
        lanGraceMillis = 3_000,
        lanConnectMillis = 500,
        pollMillis = 10,
        lanStallMillis = 500,
        manifestTimeoutMillis = 5_000,
        chunkTimeoutMillis = 5_000,
    )

    @After
    fun tearDown() {
        primaryDb.close()
        companionDb.close()
    }

    private class MemoryRelay : HistoryRelay {
        val chunks = mutableMapOf<Int, ByteArray>()
        var deleted = false

        override suspend fun put(transferId: ByteArray, index: Int, data: ByteArray) {
            synchronized(chunks) { chunks[index] = data }
        }

        override suspend fun get(transferId: ByteArray, index: Int) = synchronized(chunks) { chunks[index] }

        override suspend fun delete(transferId: ByteArray) {
            synchronized(chunks) { chunks.clear() }
            deleted = true
        }
    }

    private fun store(db: AetherDatabase): HistoryStore {
        val icons = Files.createTempDirectory("icons").toFile()
        return HistoryStore(db, GroupAvatarStore(icons, SingleAetherDispatchers(Dispatchers.IO)), TestTransactions(db))
    }

    private fun service(db: AetherDatabase, keys: IdentityKeyPair = identity, lan: Boolean) = HistoryTransferService(
        HistoryStoreHandle(store(db)),
        PersistentIdentityStore.inMemory(clock, random).also { runBlocking { it.importLocalIdentity(keys, 7) } },
        relay,
        clock,
        SingleAetherDispatchers(Dispatchers.IO),
        random,
        timing,
        lanEndpoints = { port -> if (lan) listOf("10.255.255.1:9", "127.0.0.1:$port") else emptyList() },
    )

    private val now = Instant.ofEpochMilli(clock.nowMillis())
    private val ada = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val vault = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KE")

    private suspend fun seed(count: Int) {
        primaryDb.userDao().upsertAll(
            listOf(
                UserEntity(id = "me", displayName = "Me", isSelf = true, createdAt = now, updatedAt = now),
                UserEntity(id = "ada", displayName = "Ada", username = "ada", isContact = true, createdAt = now, updatedAt = now),
            ),
        )
        val chats = primaryDb.chatDao()
        chats.insert(ChatEntity(id = ada, type = ChatType.DIRECT, peerUserId = "ada", pinnedAt = now, createdAt = now, updatedAt = now))
        chats.insert(ChatEntity(id = vault, type = ChatType.GROUP, title = "Hidden", isLocked = true, createdAt = now, updatedAt = now))
        fun message(i: Int, chat: Ulid = ada, at: Instant = now.minusSeconds(i.toLong()), viewOnce: Boolean = false) = MessageEntity(
            id = Ulid.fromBytes(ByteArray(16) { b -> if (b == 15) (i % 256).toByte() else if (b == 14) (i / 256).toByte() else 1 }),
            chatId = chat,
            senderUserId = if (i % 2 == 0) "me" else "ada",
            isOutgoing = i % 2 == 0,
            type = MessageType.TEXT,
            body = "message $i",
            status = MessageStatus.DELIVERED,
            timestamp = at,
            isViewOnce = viewOnce,
        )
        primaryDb.messageDao().insertAll((1..count).map { message(it) })
        primaryDb.messageDao().insertAll(
            listOf(
                message(count + 1, at = now.minus(Duration.ofDays(91))),
                message(count + 2, chat = vault),
                message(count + 3, viewOnce = true),
            ),
        )
    }

    private suspend fun transfer(lan: Boolean): Int {
        val primary = service(primaryDb, lan = lan)
        val companion = service(companionDb, lan = lan)
        return kotlinx.coroutines.coroutineScope {
            val sending = async { primary.send(transferId) }
            val imported = companion.receive(transferId)
            sending.await()
            imported
        }
    }

    @Test
    fun overTheLanTheRecentNonVaultHistoryArrives(): Unit = runBlocking {
        seed(1_200)
        assertEquals(1_200, transfer(lan = true))
        assertTrue("nothing but the manifest touched the relay", relay.chunks.keys == setOf(HistoryCodec.MANIFEST))
        val chat = companionDb.chatDao().get(ada)!!
        assertEquals(now, chat.pinnedAt)
        assertNull("the vault never leaves the primary", companionDb.chatDao().get(vault))
        assertEquals("ada", companionDb.userDao().get("ada")!!.username)
        assertEquals(1_200, companionDb.messageDao().observeLatest(ada, 5_000).first().size)
    }

    @Test
    fun aChatThatExistsAlreadyTakesTheHistoryAndGroupsWorkOnTheNewDevice(): Unit = runBlocking {
        seed(3)
        val group = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KF")
        val list = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KG")
        val groups = primaryDb.groupDao()
        groups.create(
            ChatEntity(id = group, type = ChatType.GROUP, title = "Choir", createdAt = now, updatedAt = now),
            GroupEntity(id = group, chatId = group, name = "Choir", createdBy = "ada", createdAt = now, updatedAt = now),
            listOf(GroupMemberEntity(group, "ada", GroupRole.OWNER, joinedAt = now), GroupMemberEntity(group, "me", joinedAt = now)),
        )
        primaryDb.chatDao().insert(ChatEntity(id = list, type = ChatType.BROADCAST, title = "All", createdAt = now, updatedAt = now))
        // A message from Ada came before the history: here her chat has another id.
        val here = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KH")
        companionDb.userDao().upsert(UserEntity(id = "ada", displayName = "ada", createdAt = now, updatedAt = now))
        companionDb.chatDao().insert(ChatEntity(id = here, type = ChatType.DIRECT, peerUserId = "ada", createdAt = now, updatedAt = now))

        assertEquals(3, transfer(lan = true))
        assertEquals(3, companionDb.messageDao().observeLatest(here, 10).first().size)
        assertNull(companionDb.chatDao().get(ada))
        assertEquals(GroupRole.OWNER, companionDb.groupDao().member(group, "ada")?.role)
        assertEquals(2, companionDb.groupDao().get(group)?.memberCount)
        assertNull("a broadcast list stays where it was made", companionDb.chatDao().get(list))
    }

    @Test
    fun withoutALanTheCompressedChunksGoThroughTheRelay(): Unit = runBlocking {
        seed(30)
        assertEquals(30, transfer(lan = false))
        assertTrue("the companion cleans the relay up", relay.deleted && relay.chunks.isEmpty())
    }

    @Test
    fun anotherAccountOrAMovedChunkIsRejected(): Unit = runBlocking {
        seed(5)
        val primary = service(primaryDb, lan = false)
        primary.send(transferId)
        val stranger = service(companionDb, keys = IdentityKeyPair.generate(random), lan = false)
        assertThrows(CryptoException::class.java, ThrowingRunnable { runBlocking { stranger.receive(transferId) } })

        relay.chunks[0] = relay.chunks.getValue(1)
        val companion = service(companionDb, lan = false)
        assertThrows(CryptoException::class.java, ThrowingRunnable { runBlocking { companion.receive(transferId) } })
    }

    @Test
    fun whatHangsOffAMessageArrivesToo(): Unit = runBlocking {
        seed(1)
        val message = primaryDb.messageDao().observeLatest(ada, 10).first().single { it.message.body == "message 1" }.message.id
        primaryDb.messageDao().upsertAttachments(
            listOf(attachment(message, 1, remoteId = "media-1"), attachment(message, 2, remoteId = null)),
        )
        primaryDb.reactionDao().upsert(ReactionEntity(message, "ada", "👍", now))
        primaryDb.starDao().star(StarredMessageEntity(message, now))
        val poll = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KM")
        primaryDb.pollDao().restore(
            PollEntity(poll, message, "Tea?", createdAt = now),
            listOf(PollOptionEntity(poll, 0, "yes"), PollOptionEntity(poll, 1, "no")),
            listOf(PollVoteEntity(poll, 1, "ada", now)),
        )

        transfer(lan = false)

        val copy = companionDb.messageDao().getWithRelations(message)!!
        val photo = copy.attachments.single()
        assertEquals("media-1", photo.remoteId)
        assertEquals(TransferState.REMOTE, photo.transferState)
        assertNull("the file itself is fetched again", photo.localPath)
        assertArrayEquals(ByteArray(32) { 7 }, photo.mediaKey!!.toByteArray())
        assertEquals("👍", copy.reactions.single().emoji)
        assertTrue(copy.isStarred)
        assertEquals(mapOf(0 to 0, 1 to 1), copy.poll!!.tally)
    }

    private fun attachment(message: Ulid, n: Int, remoteId: String?) = AttachmentEntity(
        id = Ulid.fromBytes(ByteArray(16) { n.toByte() }),
        messageId = message,
        position = n,
        kind = AttachmentKind.IMAGE,
        mimeType = "image/jpeg",
        sizeBytes = 10,
        remoteId = remoteId,
        mediaKey = ByteArray(32) { 7 }.toImmutableBytes(),
        localPath = "/primary/only.jpg",
        transferState = TransferState.DOWNLOADED,
        createdAt = now,
        updatedAt = now,
    )

    @Test
    fun aCompanionThatLeavesTheLanHalfWayIsServedByTheRelay(): Unit = runBlocking {
        seed(1_200)
        val primary = service(primaryDb, lan = true)
        kotlinx.coroutines.coroutineScope {
            val sending = async { primary.send(transferId) }
            while (relay.chunks[HistoryCodec.MANIFEST] == null) delay(10)
            val codec = HistoryCodec(identity, transferId, random)
            val manifest = codec.open(HistoryCodec.MANIFEST, relay.chunks.getValue(HistoryCodec.MANIFEST), HistoryManifest.serializer())
            LanHistoryClient.connect(manifest.lanEndpoints, transferId, 500)!!.use { it.fetchOrNull(0) }
            sending.await()
        }
        assertEquals((0 until 4).toSet() + HistoryCodec.MANIFEST, relay.chunks.keys)
    }

    @Test
    fun importingTwiceAddsNothing(): Unit = runBlocking {
        seed(10)
        val store = store(primaryDb)
        val batches = store.export(now)
        val target = store(companionDb)
        assertEquals(10, batches.sumOf { target.import(it, now, mutableMapOf()) })
        assertEquals(0, batches.sumOf { target.import(it, now, mutableMapOf()) })
    }
}
