package com.aether.core.media.transfer

import com.aether.core.common.id.Ulid
import com.aether.core.common.media.MediaRetention
import com.aether.core.common.time.FakeClock
import com.aether.core.database.model.ChunkState
import com.aether.core.database.model.TransferState
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.FakeMediaServer
import com.aether.core.media.testing.MediaDbFixture
import com.aether.core.media.testing.TestDispatchers
import com.aether.core.media.transfer.tus.TusClient
import com.aether.core.media.transfer.upload.MediaUploadException
import com.aether.core.media.transfer.upload.ResumableMediaUploader
import com.aether.core.media.transfer.upload.UploadSessionStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Random
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ResumableMediaUploaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: FakeMediaServer
    private lateinit var fixture: MediaDbFixture
    private lateinit var workspace: MediaWorkspace
    private val clock = FakeClock()

    @Before
    fun setUp() {
        server = FakeMediaServer().start()
        fixture = MediaDbFixture(clock)
        workspace = MediaWorkspace(tmp.newFolder("files"), tmp.newFolder("cache"))
    }

    @After
    fun tearDown() {
        fixture.close()
        server.close()
    }

    /** A fresh uploader instance = a fresh process (only Room + the session file survive). */
    private fun uploader() = ResumableMediaUploader(
        fixture.db.attachmentDao(),
        TusClient(server.api()),
        UploadSessionStore(workspace),
        clock,
        TestDispatchers(),
    )

    private fun payload(size: Int, seed: Long = 1): File {
        val bytes = ByteArray(size).also { Random(seed).nextBytes(it) }
        return tmp.newFile().also { it.writeBytes(bytes) }
    }

    private fun decryptUploaded(mediaId: String, key: ByteArray, plaintextLength: Long): ByteArray {
        val ciphertext = server.uploads.getValue(mediaId).data.snapshot().toByteArray()
        val cipher = MediaChunking.cipher()
        val total = MediaChunking.chunkCount(plaintextLength)
        val out = ByteArrayOutputStream()
        for (i in 0 until total) {
            val start = (i * MediaChunking.WIRE_CHUNK).toInt()
            val end = minOf(start + MediaChunking.WIRE_CHUNK, ciphertext.size)
            out.write(cipher.decryptChunk(key, i, total, ciphertext.copyOfRange(start, end)))
        }
        return out.toByteArray()
    }

    @Test
    fun uploadsEveryChunkAsOneExact64KiBPatch() = runTest {
        val file = payload(5 * MediaChunking.PLAINTEXT_CHUNK + 1234)
        val id = fixture.newOutgoingAttachment(file)
        val result = uploader().upload(id)

        assertEquals(6, result.chunkCount)
        assertEquals((0L until 6).map { it * 65536 }, server.patchOffsets.toList())
        val stored = server.uploads.getValue(result.mediaId)
        assertEquals(MediaChunking.ciphertextLength(file.length()), stored.length)
        assertArrayEquals(file.readBytes(), decryptUploaded(result.mediaId, result.mediaKey, file.length()))
        // Manifest root == SHA-256 over per-64KiB ciphertext digests, exactly what the server advertises.
        val serverDigests = MessageDigest.getInstance("SHA-256")
        val ct = stored.data.snapshot().toByteArray()
        for (off in ct.indices step 65536) {
            serverDigests.update(MessageDigest.getInstance("SHA-256").digest(ct.copyOfRange(off, minOf(off + 65536, ct.size))))
        }
        assertArrayEquals(serverDigests.digest(), result.manifestRoot)
        val row = fixture.db.attachmentDao().get(id)!!
        assertEquals(TransferState.UPLOADED, row.transferState)
        assertEquals(result.mediaId, row.remoteId)
        assertEquals(stored.length, row.transferredBytes)
    }

    @Test
    fun aMissingFileFailsTheAttachmentForGood() = runTest {
        val file = payload(MediaChunking.PLAINTEXT_CHUNK)
        val id = fixture.newOutgoingAttachment(file)
        file.delete()
        try {
            uploader().upload(id)
            fail("expected a permanent failure")
        } catch (e: MediaUploadException) {
            assertTrue(e.permanent)
        }
        assertEquals(TransferState.FAILED, fixture.db.attachmentDao().get(id)!!.transferState)
    }

    @Test
    fun abortMidUploadThenResumesFromExactLastAckedChunk() = runTest {
        val file = payload(10 * MediaChunking.PLAINTEXT_CHUNK)
        val id = fixture.newOutgoingAttachment(file)
        server.dropBeforeStoringChunk = 4
        try {
            uploader().upload(id)
            fail("expected a network failure")
        } catch (e: MediaUploadException) {
            assertFalse(e.permanent)
        }
        val ledger = fixture.db.attachmentDao().chunks(id)
        assertEquals(4, ledger.count { it.state == ChunkState.DONE })
        assertTrue(ledger.drop(4).all { it.state == ChunkState.PENDING })
        assertEquals(null, fixture.db.attachmentDao().get(id)!!.remoteId)

        server.patchOffsets.clear()
        val result = uploader().upload(id)
        // Resume starts at chunk 4 — nothing before it is resent.
        assertEquals((4L until 10).map { it * 65536 }, server.patchOffsets.toList())
        assertArrayEquals(file.readBytes(), decryptUploaded(result.mediaId, result.mediaKey, file.length()))
    }

    @Test
    fun chunkStoredButAckLostIsNotResent() = runTest {
        val file = payload(6 * MediaChunking.PLAINTEXT_CHUNK - 7)
        val id = fixture.newOutgoingAttachment(file)
        server.dropAfterStoringChunk = 2
        runCatching { uploader().upload(id) }
        // Ledger thinks chunk 2 is pending; the server has it. HEAD reconciliation must skip it.
        server.patchOffsets.clear()
        val result = uploader().upload(id)
        assertEquals((3L until 6).map { it * 65536 }, server.patchOffsets.toList())
        assertArrayEquals(file.readBytes(), decryptUploaded(result.mediaId, result.mediaKey, file.length()))
        assertTrue(fixture.db.attachmentDao().chunks(id).all { it.state == ChunkState.DONE && it.sha256 != null })
    }

    @Test
    fun checksumMismatchRetriesOnlyThatChunk() = runTest {
        val file = payload(3 * MediaChunking.PLAINTEXT_CHUNK)
        val id = fixture.newOutgoingAttachment(file)
        server.corruptNextPatches.set(2)
        val result = uploader().upload(id)
        assertEquals(listOf(0L, 0L, 0L, 65536L, 131072L), server.patchOffsets.toList())
        assertArrayEquals(file.readBytes(), decryptUploaded(result.mediaId, result.mediaKey, file.length()))
    }

    @Test
    fun expiredSessionRestartsCleanly() = runTest {
        val file = payload(4 * MediaChunking.PLAINTEXT_CHUNK)
        val id = fixture.newOutgoingAttachment(file)
        server.dropBeforeStoringChunk = 2
        runCatching { uploader().upload(id) }
        server.uploads.clear() // server-side expiry
        server.patchOffsets.clear()
        val result = uploader().upload(id)
        assertEquals((0L until 4).map { it * 65536 }, server.patchOffsets.toList())
        assertArrayEquals(file.readBytes(), decryptUploaded(result.mediaId, result.mediaKey, file.length()))
    }

    @Test
    fun identicalPlaintextIsDeduplicatedWithoutSendingBytes() = runTest {
        val bytes = ByteArray(2 * MediaChunking.PLAINTEXT_CHUNK + 99).also { Random(9).nextBytes(it) }
        val first = fixture.newOutgoingAttachment(tmp.newFile().apply { writeBytes(bytes) })
        val original = uploader().upload(first)
        server.patchOffsets.clear()
        val second = fixture.newOutgoingAttachment(tmp.newFile().apply { writeBytes(bytes) })
        val dup = uploader().upload(second)
        assertTrue(dup.deduplicated)
        assertTrue(server.patchOffsets.isEmpty())
        assertEquals(original.mediaId, dup.mediaId)
        assertArrayEquals(original.mediaKey, dup.mediaKey)
        assertArrayEquals(original.manifestRoot, dup.manifestRoot)
    }

    @Test
    fun anUploadNearItsServerExpiryIsNotReusedForAnIdenticalFile() = runTest {
        val bytes = ByteArray(MediaChunking.PLAINTEXT_CHUNK + 7).also { Random(4).nextBytes(it) }
        val original = uploader().upload(fixture.newOutgoingAttachment(tmp.newFile().apply { writeBytes(bytes) }))
        clock.advanceBy(MediaRetention.REUSE_WINDOW_MILLIS)
        server.patchOffsets.clear()
        val again = uploader().upload(fixture.newOutgoingAttachment(tmp.newFile().apply { writeBytes(bytes) }))
        assertFalse(again.deduplicated)
        assertTrue(server.patchOffsets.isNotEmpty())
        assertTrue(original.mediaId != again.mediaId)
    }

    @Test
    fun emptyFileUploadsOneTagOnlyChunk() = runTest {
        val id = fixture.newOutgoingAttachment(tmp.newFile())
        val result = uploader().upload(id)
        assertEquals(1, result.chunkCount)
        assertEquals(16L, server.uploads.getValue(result.mediaId).length)
        assertEquals(26, Ulid.parse(result.mediaId).toString().length)
    }
}
