package com.aether.core.sync.backup

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupKeys
import com.aether.core.crypto.backup.BackupQuotaExceededException
import com.aether.core.crypto.backup.BackupRestorer
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.inMemoryDatabase
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupStorageTest {
    /** Emulates the gateway's /v1/backup/ endpoints in memory. */
    private class FakeBackupServer : AetherHttpClient {
        val objects = sortedMapOf<String, ByteArray>()
        override val engine = HttpEngineKind.OKHTTP

        override suspend fun execute(request: HttpRequest): HttpResponse {
            val path = request.url.substringAfter("https://api.aether.test")
            val name = path.removePrefix("/v1/backup/objects/")
            return when {
                path.startsWith("/v1/backup/list") -> {
                    val prefix = java.net.URLDecoder.decode(path.substringAfter("prefix="), "UTF-8")
                    val names = objects.keys.filter { it.startsWith(prefix) }.joinToString(",") { "\"$it\"" }
                    ok("""{"names":[$names]}""".toByteArray())
                }
                request.method == "PUT" && name.startsWith("full/") ->
                    response(413, """{"code":"quota_exceeded","message":"the account's backup quota is used up"}""".toByteArray())
                request.method == "PUT" && name.startsWith("huge/") ->
                    response(413, """{"code":"too_large","message":"object exceeds the size limit"}""".toByteArray())
                request.method == "PUT" -> {
                    objects[name] = request.body!!
                    response(204)
                }
                request.method == "HEAD" -> response(if (name in objects) 200 else 404)
                request.method == "DELETE" -> {
                    objects.remove(name)
                    response(204)
                }
                else -> objects[name]?.let(::ok) ?: response(404, """{"code":"not_found"}""".toByteArray())
            }
        }

        private fun ok(body: ByteArray) = response(200, body)

        private fun response(code: Int, body: ByteArray = ByteArray(0)) = HttpResponse(code, emptyMap(), body, "h2", engine)
    }

    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private val spool: File = Files.createTempDirectory("spool").toFile()
    private val dispatchers = SingleAetherDispatchers(Dispatchers.Unconfined)
    private val server = FakeBackupServer()
    private val store: BackupBlobStore =
        HttpBackupBlobStore(AuthenticatedHttp({ server }, NetworkConfig("https://api.aether.test")) { "tok" })

    @After
    fun tearDown() {
        db.close()
        spool.deleteRecursively()
    }

    @Test
    fun blobStoreSpeaksTheBackupEndpoints(): Unit = runBlocking {
        assertFalse(store.exists("chunk/ab"))
        store.put("chunk/ab", byteArrayOf(1, 2))
        assertTrue(store.exists("chunk/ab"))
        assertArrayEquals(byteArrayOf(1, 2), store.get("chunk/ab"))
        store.put("manifest/01", byteArrayOf(3))
        assertEquals(listOf("chunk/ab"), store.list("chunk/"))
        store.delete("chunk/ab")
        store.delete("chunk/ab")
        assertFalse(store.exists("chunk/ab"))
        assertEquals(listOf("manifest/01"), store.list(""))
        assertThrows(BackupQuotaExceededException::class.java) { runBlocking { store.put("full/x", byteArrayOf(1)) } }
        val tooLarge = assertThrows(ApiException::class.java) { runBlocking { store.put("huge/x", byteArrayOf(1)) } }
        assertEquals("only the quota answer means the quota is full", "too_large", tooLarge.errorCode)
        try {
            store.get("chunk/missing")
            error("expected FileNotFoundException")
        } catch (_: FileNotFoundException) {
            // expected
        }
    }

    @Test
    fun snapshotDumpsDurableTablesAndRoundTripsThroughTheBackupEngine(): Unit = runBlocking {
        val chat = fx.seedChat(db)
        val message = fx.outgoing(chat.id, "backed up")
        db.messageDao().insertIncoming(message, countAsUnread = false, mentionsSelf = false)
        db.attachmentDao().upsert(
            AttachmentEntity(
                id = fx.ulids.next(),
                messageId = message.message.id,
                kind = AttachmentKind.IMAGE,
                mimeType = "image/webp",
                sizeBytes = 1234,
                remoteId = "media-1",
                mediaKey = ByteArray(32) { 1 }.toImmutableBytes(),
                sha256 = ByteArray(32) { 2 }.toImmutableBytes(),
                transferState = TransferState.UPLOADED,
                createdAt = fx.now(),
                updatedAt = fx.now(),
            ),
        )
        val source = DatabaseSnapshotSource(db, spool, dispatchers)
        val names = source.streams().map { it.name }
        assertTrue("table/messages" in names && "table/chats" in names)
        assertTrue(names.none { it == "table/outbox" || it.startsWith("table/messages_fts") || it == "table/room_master_table" })

        val dump = source.streams().first { it.name == "table/messages" }.open().use { DataInputStream(it).readAllBytes() }
        assertEquals(DatabaseSnapshotSource.MAGIC, DataInputStream(dump.inputStream()).readUTF())
        assertTrue(String(dump, Charsets.ISO_8859_1).contains("backed up"))
        assertTrue("spool files are deleted on close", spool.listFiles()!!.isEmpty())

        // Media ids and keys travel in the attachment rows only, so the manifest does not grow with the media count.
        assertTrue(source.mediaManifest().isEmpty())
        val attachments = source.streams().first { it.name == "table/attachments" }.open().use { it.readBytes() }
        assertTrue(String(attachments, Charsets.ISO_8859_1).contains("media-1"))

        val descriptor = BackupKeys.newDescriptor(KdfDescriptor.Type.PASSKEY_PRF)
        val keys = BackupKeys.derive(BackupCredential.PasskeyPrf(ByteArray(32) { 9 }), descriptor)
        val first = BackupEngine(store, source, clock, dispatchers).createBackup(keys, 1)
        assertTrue(first.uploadedChunks > 0)
        val second = BackupEngine(store, source, clock, dispatchers).createBackup(keys, 2)
        assertEquals("unchanged tables are deduplicated", 0, second.uploadedChunks)
        assertTrue(server.objects.keys.any { it.startsWith("manifest/") })
        assertEquals(KdfDescriptor.Type.PASSKEY_PRF, BackupRestorer(store, dispatchers).descriptor().type)
    }
}
