package com.aether.core.sync.backup

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupKeys
import com.aether.core.crypto.backup.BackupRestorer
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageBundle
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A backup of one phone's database is brought into another's. */
@RunWith(RobolectricTestRunner::class)
class DatabaseRestoreTest {
    private class MemoryStore : BackupBlobStore {
        val blobs = ConcurrentHashMap<String, ByteArray>()

        override suspend fun exists(name: String) = blobs.containsKey(name)

        override suspend fun put(name: String, data: ByteArray) {
            blobs[name] = data
        }

        override suspend fun get(name: String) = blobs[name] ?: throw FileNotFoundException(name)

        override suspend fun list(prefix: String) = blobs.keys.filter { it.startsWith(prefix) }

        override suspend fun delete(name: String) {
            blobs.remove(name)
        }
    }

    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val old = inMemoryDatabase(clock)
    private val new = inMemoryDatabase(clock)
    private val dir: File = Files.createTempDirectory("restore").toFile()
    private val spool = File(dir, "in")
    private val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    private val store = MemoryStore()
    private val prf = ByteArray(32) { 9 }

    @After
    fun tearDown() {
        old.close()
        new.close()
        dir.deleteRecursively()
    }

    private suspend fun backUp() {
        val keys = BackupKeys.derive(BackupCredential.PasskeyPrf(prf), BackupKeys.newDescriptor(KdfDescriptor.Type.PASSKEY_PRF))
        BackupEngine(store, DatabaseSnapshotSource(old, File(dir, "out"), dispatchers), clock, dispatchers).createBackup(keys, 1)
    }

    private suspend fun restore(): DatabaseRestoreSink {
        val sink = DatabaseRestoreSink(new, TestTransactions(new), spool, clock, dispatchers)
        BackupRestorer(store, dispatchers).restore(BackupCredential.PasskeyPrf(prf), sink)
        assertTrue("no plaintext spool stays behind", spool.listFiles().isNullOrEmpty())
        return sink
    }

    private suspend fun AetherDatabase.say(message: MessageBundle) =
        messageDao().insertIncoming(message, countAsUnread = false, mentionsSelf = false)

    private suspend fun setStatus(message: MessageBundle, status: MessageStatus) = old.openHelper.writableDatabase.execSQL(
        "UPDATE messages SET status = ? WHERE id = ?",
        arrayOf<Any>(status.code, message.message.id.toString()),
    )

    private fun AetherDatabase.orphans(): Int = openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count }

    @Test
    fun anEmptyPhoneGetsEverythingBack(): Unit = runBlocking {
        val chat = fx.seedChat(old)
        val sent = fx.outgoing(chat.id, "remember the harbour")
        val unsent = fx.outgoing(chat.id, "never left")
        old.say(sent)
        old.say(unsent)
        setStatus(sent, MessageStatus.READ)
        setStatus(unsent, MessageStatus.QUEUED)
        old.attachmentDao().upsert(
            AttachmentEntity(
                id = fx.ulids.next(),
                messageId = sent.message.id,
                kind = AttachmentKind.IMAGE,
                mimeType = "image/webp",
                sizeBytes = 1234,
                localPath = "/data/old-phone/photo.webp",
                remoteId = "media-1",
                mediaKey = ByteArray(32) { 1 }.toImmutableBytes(),
                sha256 = ByteArray(32) { 2 }.toImmutableBytes(),
                transferState = TransferState.UPLOADED,
                createdAt = fx.now(),
                updatedAt = fx.now(),
            ),
        )
        backUp()

        val sink = restore()

        assertEquals(2, sink.restoredMessages)
        assertEquals("remember the harbour", new.messageDao().get(sent.message.id)!!.body)
        assertEquals(MessageStatus.READ, new.messageDao().get(sent.message.id)!!.status)
        assertEquals("nothing would ever send it", MessageStatus.FAILED, new.messageDao().get(unsent.message.id)!!.status)
        assertEquals(chat.id, new.chatDao().findDirectChat(Fixtures.PEER)!!.id)
        assertNotNull(new.userDao().get(Fixtures.PEER))
        new.openHelper.readableDatabase.query("SELECT local_path, transfer_state, remote_id FROM attachments").use {
            assertTrue(it.moveToFirst())
            assertTrue("the file is on the old phone", it.isNull(0))
            assertEquals(TransferState.REMOTE.code, it.getInt(1))
            assertEquals("media-1", it.getString(2))
        }
        new.openHelper.readableDatabase.query("SELECT COUNT(*) FROM messages_fts WHERE messages_fts MATCH 'harbour'").use {
            it.moveToFirst()
            assertEquals("restored messages can be searched", 1, it.getInt(0))
        }
        assertEquals(0, new.orphans())
    }

    @Test
    fun whatArrivedSinceSigningInStaysInTheSameChat(): Unit = runBlocking {
        val oldChat = fx.seedChat(old)
        val before = fx.outgoing(oldChat.id, "from the old phone")
        old.say(before)
        old.userDao().upsert(fx.user(Fixtures.PEER).copy(displayName = "Grace", isContact = true))
        backUp()
        clock.advanceBy(60_000)
        val newChat = fx.seedChat(new)
        new.userDao().upsert(fx.user(Fixtures.PEER).copy(displayName = "", isContact = false, identityVerified = true))
        val since = fx.outgoing(newChat.id, "from the new phone")
        new.say(since)

        restore()
        restore()

        assertNull("one chat with the same person, not two", new.chatDao().get(oldChat.id))
        assertEquals(newChat.id, new.messageDao().get(before.message.id)!!.chatId)
        assertEquals(newChat.id, new.messageDao().get(since.message.id)!!.chatId)
        val peer = new.userDao().get(Fixtures.PEER)!!
        assertEquals("Grace", peer.displayName)
        assertTrue(peer.isContact)
        assertTrue("this phone's own check stands", peer.identityVerified)
        assertEquals(since.message.id, new.chatDao().get(newChat.id)!!.lastMessageId)
        assertEquals(0, new.orphans())
    }

    @Test
    fun aMessageStillToBeSentIsNotTheChatsPreview(): Unit = runBlocking {
        val chat = fx.seedChat(old)
        val sent = fx.outgoing(chat.id, "sent")
        old.say(sent)
        clock.advanceBy(1_000)
        val later = fx.outgoing(chat.id, "for later")
        old.say(later)
        old.openHelper.writableDatabase.execSQL(
            "UPDATE messages SET scheduled_at = ?, status = ? WHERE id = ?",
            arrayOf<Any>(clock.nowMillis() + 3_600_000, MessageStatus.SCHEDULED.code, later.message.id.toString()),
        )
        backUp()
        restore()
        assertEquals(sent.message.id, new.chatDao().get(chat.id)!!.lastMessageId)
    }

    @Test
    fun rowsWithoutTheirParentAreLeftOut(): Unit = runBlocking {
        val chat = fx.seedChat(old)
        val message = fx.outgoing(chat.id, "of a chat that is not in the dump")
        old.say(message)
        old.openHelper.writableDatabase.apply {
            execSQL("PRAGMA foreign_keys = OFF")
            execSQL("DELETE FROM chats")
        }
        backUp()
        restore()
        assertNull(new.messageDao().get(message.message.id))
        assertEquals(0, new.orphans())
    }

    @Test
    fun aDamagedBackupLeavesThePhoneAsItWas(): Unit = runBlocking {
        old.say(fx.outgoing(fx.seedChat(old).id, "text"))
        backUp()
        val chunk = store.blobs.keys.filter { it.startsWith("chunk/") }.max()
        store.blobs[chunk] = store.blobs.getValue(chunk).copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertThrows(Exception::class.java) { runBlocking { restore() } }
        assertNull(new.chatDao().findDirectChat(Fixtures.PEER))
        assertTrue(spool.listFiles().isNullOrEmpty())
    }
}
