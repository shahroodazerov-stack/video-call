package com.aether.core.media.transfer.download

import com.aether.core.common.ConstantTime
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.common.media.InlineNote
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.model.TransferState
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.transfer.MediaChunking
import com.aether.core.media.transfer.tus.TusException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Full-file download into `cache/media/downloads` with the same 64 KB chunk ledger as uploads: each decrypted
 * chunk is written in place into a `.part` file and marked DONE, so a 2G drop resumes at the first missing chunk.
 * On completion the plaintext SHA-256 is checked (constant time) against the attachment pointer before the file is
 * published via `local_path`.
 */
@Singleton
class ResumableMediaDownloader @Inject constructor(
    private val dao: AttachmentDao,
    private val reader: EncryptedChunkReader,
    private val store: EncryptedChunkStore,
    private val workspace: MediaWorkspace,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    /**
     * One lock per attachment, because its callers share the `.part` file and the ledger.
     * ponytail: entries live as long as the process (about 100 bytes each); reference-count them if that ever matters.
     */
    private val locks = ConcurrentHashMap<Ulid, Mutex>()

    /** Safe to call while the same attachment is already downloading: the later caller waits and gets the same file. */
    suspend fun download(attachmentId: Ulid, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): File =
        locks.computeIfAbsent(attachmentId) { Mutex() }.withLock { downloadLocked(attachmentId, onProgress) }

    private suspend fun downloadLocked(attachmentId: Ulid, onProgress: (done: Long, total: Long) -> Unit): File =
        withContext(dispatchers.io) {
            val row = dao.get(attachmentId) ?: throw IOException("unknown attachment")
            row.localPath?.let(::File)?.takeIf { it.isFile }?.let { return@withContext it }
            val remote = row.remoteId ?: throw IOException("attachment has no remote object")
            val key = row.mediaKey?.toByteArray() ?: throw IOException("attachment has no key")
            val spec = EncryptedMediaSpec(remote, key, row.sizeBytes)
            val cipherLength = MediaChunking.ciphertextLength(row.sizeBytes)
            val part = File(workspace.downloadsDir, "$attachmentId.part")
            // The ledger is shared with the upload direction: only a download already in progress (with its partial
            // file still present) may resume from it; anything else starts a fresh download ledger.
            if (row.transferState != TransferState.DOWNLOADING || !part.isFile) {
                dao.deleteChunks(attachmentId)
                part.delete()
            }
            dao.prepareChunks(attachmentId, cipherLength, MediaChunking.WIRE_CHUNK, now())
            dao.updateTransfer(attachmentId, TransferState.DOWNLOADING, dao.doneBytes(attachmentId), now())
            try {
                RandomAccessFile(part, "rw").use { raf ->
                    raf.setLength(row.sizeBytes)
                    while (true) {
                        val pending = dao.pendingChunks(attachmentId, BATCH)
                        if (pending.isEmpty()) break
                        for (chunk in pending) {
                            ensureActive()
                            val plaintext = try {
                                val copy = if (row.mimeType == InlineNote.MIME && chunk.chunkIndex == 0) {
                                    InlineNote.received.get(attachmentId, remote)
                                } else {
                                    null
                                }
                                reader.download(spec, chunk.chunkIndex.toLong(), copy)
                            } catch (e: TusException) {
                                if (!e.isGone) throw e
                                part.delete()
                                dao.deleteChunks(attachmentId)
                                dao.updateTransfer(attachmentId, TransferState.EXPIRED, 0, now())
                                throw MediaUnavailableException("media no longer on the server", e)
                            }
                            raf.seek(chunk.chunkIndex.toLong() * MediaChunking.PLAINTEXT_CHUNK)
                            raf.write(plaintext)
                            plaintext.wipe()
                            onProgress(dao.completeChunk(attachmentId, chunk.chunkIndex, null, now()), cipherLength)
                        }
                    }
                }
                val expected = row.sha256?.toByteArray()
                if (expected != null && !ConstantTime.equals(sha256(part), expected)) {
                    part.delete()
                    dao.deleteChunks(attachmentId)
                    dao.updateTransfer(attachmentId, TransferState.FAILED, 0, now())
                    throw MediaIntegrityException("plaintext digest mismatch")
                }
                val target = File(workspace.downloadsDir, attachmentId.toString() + extensionFor(row.mimeType))
                if (!part.renameTo(target)) throw IOException("could not publish download")
                dao.setLocalPath(attachmentId, target.absolutePath, now())
                dao.updateTransfer(attachmentId, TransferState.DOWNLOADED, cipherLength, now())
                store.evict(remote)
                target
            } finally {
                key.wipe()
            }
        }

    private fun sha256(file: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest()
    }

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    companion object {
        private const val BATCH = 64
        private const val BUFFER = 256 * 1024

        fun extensionFor(mime: String): String = when (mime) {
            "image/webp" -> ".webp"
            "image/avif" -> ".avif"
            "image/jpeg" -> ".jpg"
            "image/png" -> ".png"
            "image/gif" -> ".gif"
            "video/mp4" -> ".mp4"
            "audio/ogg", "audio/opus" -> ".ogg"
            "audio/mp4", "audio/aac" -> ".m4a"
            "audio/mpeg" -> ".mp3"
            "application/pdf" -> ".pdf"
            else -> ""
        }
    }
}
