package com.aether.core.media.transfer

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import com.aether.core.common.time.FakeClock
import com.aether.core.database.model.TransferState
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.FakeMediaServer
import com.aether.core.media.testing.MediaDbFixture
import com.aether.core.media.testing.TestDispatchers
import com.aether.core.media.transfer.download.ChunkFetcher
import com.aether.core.media.transfer.download.EncryptedChunkDataSource
import com.aether.core.media.transfer.download.EncryptedChunkReader
import com.aether.core.media.transfer.download.EncryptedChunkStore
import com.aether.core.media.transfer.download.EncryptedMediaSpec
import com.aether.core.media.transfer.download.EncryptedMediaUris
import com.aether.core.media.transfer.download.MediaIntegrityException
import com.aether.core.media.transfer.download.MediaUnavailableException
import com.aether.core.media.transfer.download.RangeChunkFetcher
import com.aether.core.media.transfer.download.ResumableMediaDownloader
import com.aether.core.media.transfer.download.RoomEncryptedMediaResolver
import com.aether.core.media.transfer.tus.TusClient
import com.aether.core.media.transfer.upload.ResumableMediaUploader
import com.aether.core.media.transfer.upload.UploadSessionStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EncryptedChunkDataSourceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: FakeMediaServer
    private lateinit var fixture: MediaDbFixture
    private lateinit var workspace: MediaWorkspace
    private val clock = FakeClock()
    private lateinit var plaintext: ByteArray
    private lateinit var uri: Uri
    private lateinit var mediaId: String

    @Before
    fun setUp() = runTest {
        server = FakeMediaServer().start()
        fixture = MediaDbFixture(clock)
        workspace = MediaWorkspace(tmp.newFolder("files"), tmp.newFolder("cache"))
        plaintext = ByteArray(7 * MediaChunking.PLAINTEXT_CHUNK + 4321).also { Random(3).nextBytes(it) }
        val file = tmp.newFile().apply { writeBytes(plaintext) }
        val id = fixture.newOutgoingAttachment(file)
        val tus = TusClient(server.api())
        mediaId = ResumableMediaUploader(fixture.db.attachmentDao(), tus, UploadSessionStore(workspace), clock, TestDispatchers())
            .upload(id).mediaId
        uri = EncryptedMediaUris.forAttachment(id)
    }

    @After
    fun tearDown() {
        fixture.close()
        server.close()
    }

    private fun store() = EncryptedChunkStore(workspace)

    private fun reader() = EncryptedChunkReader(RangeChunkFetcher(server.api(), TusClient(server.api()), clock), store())

    @Test
    fun authenticCopyAvoidsFetchAndCorruptCopyUsesRemote() = runTest {
        val data = byteArrayOf(1, 2, 3)
        val spec = EncryptedMediaSpec(mediaId, ByteArray(32), data.size.toLong())
        val copy = MediaChunking.cipher().encryptChunk(spec.mediaKey, 0L, 1L, data).ciphertext
        var calls = 0
        val fetcher = ChunkFetcher { _, _, _, _ ->
            calls++
            copy
        }
        val reader = EncryptedChunkReader(fetcher, store())
        assertArrayEquals(data, reader.download(spec, 0L, copy))
        assertEquals(0, calls)
        assertArrayEquals(data, reader.download(spec, 0L, ByteArray(copy.size)))
        assertEquals(1, calls)
    }

    private fun source() = EncryptedChunkDataSource(RoomEncryptedMediaResolver(fixture.db.attachmentDao()), reader())

    private fun readAll(ds: EncryptedChunkDataSource, spec: DataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(10_000)
        ds.open(spec)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        ds.close()
        return out.toByteArray()
    }

    @Test
    fun streamsWholeObject() {
        val ds = source()
        assertArrayEquals(plaintext, readAll(ds, DataSpec(uri)))
        assertEquals(8, server.rangeRequests.size)
    }

    @Test
    fun seekFetchesOnlyTheCoveringChunk() {
        val position = 5L * MediaChunking.PLAINTEXT_CHUNK + 100
        val bytes = readAll(source(), DataSpec.Builder().setUri(uri).setPosition(position).setLength(500).build())
        assertArrayEquals(plaintext.copyOfRange(position.toInt(), position.toInt() + 500), bytes)
        assertEquals(listOf("bytes=327680-393215"), server.rangeRequests.toList())
    }

    @Test
    fun readAcrossChunkBoundaryAndCacheReuse() {
        val position = MediaChunking.PLAINTEXT_CHUNK - 10L
        val spec = DataSpec.Builder().setUri(uri).setPosition(position).setLength(30).build()
        assertArrayEquals(plaintext.copyOfRange(position.toInt(), position.toInt() + 30), readAll(source(), spec))
        assertEquals(2, server.rangeRequests.size)
        readAll(source(), spec)
        assertEquals("second read served from the encrypted chunk cache", 2, server.rangeRequests.size)
    }

    @Test
    fun tamperedCacheEntryIsRefetched() {
        readAll(source(), DataSpec.Builder().setUri(uri).setLength(10).build())
        val cached = File(File(workspace.chunkCacheDir, mediaId), "0")
        cached.writeBytes(cached.readBytes().also { it[100] = (it[100].toInt() xor 1).toByte() })
        assertArrayEquals(plaintext.copyOfRange(0, 10), readAll(source(), DataSpec.Builder().setUri(uri).setLength(10).build()))
        assertEquals(2, server.rangeRequests.size)
    }

    @Test
    fun tamperedServerBytesFailAuthentication() {
        val upload = server.uploads.getValue(mediaId)
        val bytes = upload.data.snapshot().toByteArray().also { it[70_000] = (it[70_000].toInt() xor 0x55).toByte() }
        upload.data.clear()
        upload.data.write(bytes)
        try {
            readAll(source(), DataSpec.Builder().setUri(uri).setPosition(MediaChunking.PLAINTEXT_CHUNK.toLong()).setLength(10).build())
            fail("tampering must be detected")
        } catch (e: androidx.media3.datasource.DataSourceException) {
            assertTrue(e.cause is MediaIntegrityException)
        }
    }

    @Test
    fun fullDownloadVerifiesDigestAndPublishesFile() = runTest {
        val id = checkNotNull(EncryptedMediaUris.attachmentId(uri))
        fixture.db.attachmentDao().setLocalPath(id, null, java.time.Instant.EPOCH)
        val downloader = ResumableMediaDownloader(fixture.db.attachmentDao(), reader(), store(), workspace, clock, TestDispatchers())
        val file = downloader.download(id)
        assertArrayEquals(plaintext, file.readBytes())
        assertEquals(file.absolutePath, fixture.db.attachmentDao().get(id)!!.localPath)
    }

    @Test
    fun overlappingDownloadsOfOneAttachmentShareTheResult() = runTest {
        val id = checkNotNull(EncryptedMediaUris.attachmentId(uri))
        fixture.db.attachmentDao().setLocalPath(id, null, java.time.Instant.EPOCH)
        val dispatchers = TestDispatchers(Dispatchers.IO)
        val downloader = ResumableMediaDownloader(fixture.db.attachmentDao(), reader(), store(), workspace, clock, dispatchers)
        val files = List(2) { async(Dispatchers.IO) { downloader.download(id) } }.awaitAll()
        assertEquals(files[0], files[1])
        assertArrayEquals(plaintext, files[0].readBytes())
        assertEquals("each chunk is fetched once", 8, server.rangeRequests.size)
    }

    @Test
    fun anObjectTheServerDroppedEndsAsExpiredInsteadOfRetrying() = runTest {
        val id = checkNotNull(EncryptedMediaUris.attachmentId(uri))
        fixture.db.attachmentDao().setLocalPath(id, null, java.time.Instant.EPOCH)
        server.uploads.remove(mediaId)
        val downloader = ResumableMediaDownloader(fixture.db.attachmentDao(), reader(), store(), workspace, clock, TestDispatchers())
        try {
            downloader.download(id)
            fail("an object the server no longer has cannot be downloaded")
        } catch (expected: MediaUnavailableException) {
            assertEquals(TransferState.EXPIRED, fixture.db.attachmentDao().get(id)!!.transferState)
        }
    }
}
