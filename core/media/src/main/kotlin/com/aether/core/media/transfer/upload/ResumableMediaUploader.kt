package com.aether.core.media.transfer.upload

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.media.InlineNote
import com.aether.core.common.media.MediaRetention
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.crypto.media.EncryptedChunk
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.ChunkState
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.media.transfer.MediaChunking
import com.aether.core.media.transfer.tus.TusClient
import com.aether.core.media.transfer.tus.TusException
import com.aether.core.media.voice.LowRateVoice
import com.aether.core.network.nqe.NetworkQualityEstimator
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Upload failure; [permanent] failures (bad input, rejected by the server) must not be retried. */
class MediaUploadException(
    message: String,
    val permanent: Boolean,
    cause: Throwable? = null,
    val waitingBeforeTransfer: Boolean = false,
) : IOException(message, cause)

/** A completed upload: everything the E2EE `MediaAttachment` pointer needs besides presentation metadata. */
class UploadedMedia(
    val attachmentId: Ulid,
    /** Server media id (26-char ULID). */
    val mediaId: String,
    val mediaKey: ByteArray,
    val plaintextSha256: ByteArray,
    val plaintextSize: Long,
    val chunkCount: Int,
    val chunkHashes: List<ByteArray>,
    /** True when an identical, already uploaded plaintext was reused and no byte was sent. */
    val deduplicated: Boolean,
) {
    val wireChunkSize: Int get() = MediaChunking.WIRE_CHUNK

    /** SHA-256 over the concatenated chunk digests — equals the server's `Aether-Chunk-Manifest-SHA256`. */
    val manifestRoot: ByteArray
        get() = MessageDigest.getInstance("SHA-256").run {
            chunkHashes.forEach(::update)
            digest()
        }

    val mediaIdBytes: ByteArray get() = Ulid.parse(mediaId).toBytes()
}

/**
 * Phase 124 — 64 KB chunked, resumable, end-to-end encrypted uploads.
 *
 * 1. The plaintext SHA-256 is computed and checked against already uploaded attachments (dedup: forwarding the same
 *    photo again sends zero bytes). Otherwise a fresh 32-byte media key is generated and persisted with the hash
 *    *before* any byte leaves the device: per-chunk keys and nonces are HKDF(mediaKey, index), so re-encrypting chunk
 *    `i` after a restart yields bit-identical ciphertext and resuming never needs stored ciphertext.
 * 2. The Room chunk ledger (`attachment_chunks`) is created idempotently; the tus upload URL is persisted in
 *    [UploadSessionStore].
 * 3. A HEAD reconciles the ledger with the server's authoritative `Upload-Offset` (covers "server stored the chunk,
 *    the app died before writing DONE"), then chunks are encrypted on the fly and PATCHed one by one from the exact
 *    last acknowledged chunk. 460 (checksum mismatch) retries that chunk, 409 re-reconciles, 404/410 restarts the
 *    session. `remote_id` and `UPLOADED` are written only when every chunk is acknowledged.
 */
@Singleton
class ResumableMediaUploader @Inject constructor(
    private val dao: AttachmentDao,
    private val tus: TusClient,
    private val sessions: UploadSessionStore,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    private val cipher = MediaChunking.cipher()

    @Inject
    lateinit var estimator: NetworkQualityEstimator

    @Inject
    lateinit var outbox: OutboxDao

    private suspend fun yieldToMessages() {
        if (::outbox.isInitialized && outbox.ready(now(), 1).isNotEmpty()) {
            throw MediaUploadException("waiting for queued messages", permanent = false)
        }
    }

    private suspend fun yieldBeforeUpload(entity: AttachmentEntity, length: Long, note: Boolean) {
        // A fresh process has no rate sample yet. Yield before deduplication
        // or creation opens an HTTP connection. New ordinary chat traffic
        // cannot indefinitely starve an older attachment.
        if (
            !note && length > INTERACTIVE_LIMIT && ::outbox.isInitialized &&
            outbox.precedesUpload(OutboxKind.MESSAGE, entity.createdAt, now())
        ) {
            throw MediaUploadException("waiting for earlier messages", permanent = false, waitingBeforeTransfer = true)
        }
    }

    private fun yieldBulk(bytes: Long, beforeTransfer: Boolean = false) {
        if (bytes > INTERACTIVE_LIMIT && ::estimator.isInitialized && estimator.scarce()) {
            throw MediaUploadException(
                "waiting for sufficient bandwidth",
                permanent = false,
                waitingBeforeTransfer = beforeTransfer,
            )
        }
    }

    suspend fun upload(attachmentId: Ulid, onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }): UploadedMedia =
        withContext(dispatchers.io) {
            try {
                uploadOnce(attachmentId, onProgress)
            } catch (e: MediaUploadException) {
                // Every permanent refusal (missing or changed file, too large, server rejection) leaves the row FAILED:
                // the chat layer then fails the message so the user can retry it instead of it waiting forever.
                if (e.permanent && dao.get(attachmentId) != null) {
                    dao.updateTransfer(attachmentId, TransferState.FAILED, dao.doneBytes(attachmentId), now())
                }
                throw e
            }
        }

    private suspend fun CoroutineScope.uploadOnce(attachmentId: Ulid, onProgress: (Long, Long) -> Unit): UploadedMedia {
        var entity = dao.get(attachmentId) ?: throw MediaUploadException("unknown attachment", permanent = true)
        if (entity.transferState == TransferState.UPLOADED && entity.remoteId != null) return finished(entity, false)
        val file = entity.localPath?.let(::File)?.takeIf { it.isFile } ?: throw MediaUploadException("missing local file", true)
        val length = file.length()
        if (length > MediaChunking.MAX_PLAINTEXT_BYTES) throw MediaUploadException("file exceeds 2 GiB", permanent = true)

        val note = entity.mimeType == LowRateVoice.MIME && length in 1L..LowRateVoice.MAX_BYTES.toLong()
        yieldBeforeUpload(entity, length, note)
        if (note && ::estimator.isInitialized && estimator.scarce()) yieldToMessages() else yieldBulk(length, beforeTransfer = true)
        if (entity.mediaKey == null || entity.sha256 == null) {
            val sha = sha256(file)
            dedupCandidate(entity, sha, length)?.let { return adoptDuplicate(entity, it, sha) }
            entity = entity.copy(
                mediaKey = cipher.generateMediaKey().let { k -> k.toImmutableBytes().also { k.wipe() } },
                sha256 = sha.toImmutableBytes(),
                sizeBytes = length,
                transferState = TransferState.UPLOADING,
                updatedAt = now(),
            )
            dao.upsert(entity)
        } else if (entity.sizeBytes != length || !sha256(file).contentEquals(checkNotNull(entity.sha256).toByteArray())) {
            throw MediaUploadException("local file changed after encryption keys were fixed", permanent = true)
        }

        val totalCipher = MediaChunking.ciphertextLength(length)
        val totalChunks = MediaChunking.chunkCount(length)
        dao.prepareChunks(attachmentId, totalCipher, MediaChunking.WIRE_CHUNK, now())
        dao.updateTransfer(attachmentId, TransferState.UPLOADING, dao.doneBytes(attachmentId), now())
        val key = checkNotNull(entity.mediaKey).toByteArray()
        return try {
            RandomAccessFile(file, "r").use { raf ->
                var url = openSession(attachmentId, totalCipher)
                val progress = UploadProgress()
                while (true) {
                    ensureActive()
                    val pending = dao.pendingChunks(attachmentId, BATCH)
                    if (pending.isEmpty()) break
                    val indices = pending.map { it.chunkIndex }
                    progress.attempt(indices.first())
                    val step = sendBatch(attachmentId, url, raf, key, length, totalChunks, indices, totalCipher, note, onProgress)
                    when (step) {
                        Step.CONTINUE -> progress.completedBatch()
                        Step.RETRY_CHUNK -> Unit
                        Step.RECONCILE -> {
                            val info = tus.head(url)
                            if (info.length != totalCipher) throw MediaUploadException("upload length changed", permanent = false)
                            reconcile(attachmentId, info.offset, totalCipher)
                        }
                        Step.RESTART -> {
                            progress.restart()
                            url = restartSession(attachmentId, totalCipher)
                        }
                    }
                }
                val hashes = finalHashes(attachmentId, raf, key, length, totalChunks)
                val mediaId = url.substringAfterLast('/').substringBefore('?')
                dao.setRemote(attachmentId, mediaId, TransferState.UPLOADED, now())
                sessions.clear(attachmentId)
                SafeLogger.i(TAG) { "upload complete: $totalChunks chunks" }
                UploadedMedia(
                    attachmentId = attachmentId,
                    mediaId = mediaId,
                    mediaKey = key.copyOf(),
                    plaintextSha256 = checkNotNull(entity.sha256).toByteArray(),
                    plaintextSize = length,
                    chunkCount = hashes.size,
                    chunkHashes = hashes,
                    deduplicated = false,
                )
            }
        } catch (e: TusException) {
            throw MediaUploadException(e.message ?: "upload rejected", e.isPermanent, e)
        } finally {
            key.wipe()
        }
    }

    /** Abandons an upload: terminates the server session, drops the ledger and marks the row cancelled. */
    suspend fun cancel(attachmentId: Ulid) = withContext(dispatchers.io) {
        sessions.get(attachmentId)?.let { url -> runCatching { tus.terminate(url) } }
        sessions.clear(attachmentId)
        dao.deleteChunks(attachmentId)
        dao.updateTransfer(attachmentId, TransferState.CANCELLED, 0, now())
    }

    private enum class Step { CONTINUE, RECONCILE, RESTART, RETRY_CHUNK }

    private suspend fun sendBatch(
        id: Ulid,
        url: String,
        raf: RandomAccessFile,
        key: ByteArray,
        length: Long,
        totalChunks: Long,
        indices: List<Int>,
        totalCipher: Long,
        note: Boolean,
        onProgress: (Long, Long) -> Unit,
    ): Step {
        for (index in indices) {
            val checkpoint = note && ::estimator.isInitialized && estimator.scarce()
            if (!checkpoint) yieldBulk(length)
            val chunk = encrypt(raf, key, index.toLong(), length, totalChunks)
            dao.markChunk(id, index, ChunkState.IN_FLIGHT, null, now())
            try {
                val offset = MediaChunking.wireOffset(index.toLong())
                val resumed = if (checkpoint) {
                    tus.checkpoint(url, chunk.ciphertext, chunk.sha256) { yieldToMessages() }
                } else {
                    null
                }
                val next = resumed ?: run {
                    yieldBulk(length)
                    tus.patch(url, offset, chunk.ciphertext, chunk.sha256)
                }
                if (next != offset + chunk.ciphertext.size) {
                    dao.markChunk(id, index, ChunkState.PENDING, null, now())
                    return Step.RECONCILE
                }
            } catch (e: TusException) {
                dao.markChunk(id, index, if (e.isChecksumMismatch) ChunkState.FAILED else ChunkState.PENDING, null, now())
                return when {
                    e.isChecksumMismatch -> Step.RETRY_CHUNK
                    e.isOffsetConflict -> Step.RECONCILE
                    e.isGone -> Step.RESTART
                    else -> throw e
                }
            } catch (e: IOException) {
                // Unknown whether the server stored it: the next run's HEAD decides.
                dao.markChunk(id, index, ChunkState.PENDING, null, now())
                throw MediaUploadException("network failure during chunk upload", permanent = false, cause = e)
            }
            if (note && totalChunks == 1L) {
                val remote = url.substringAfterLast('/').substringBefore('?')
                InlineNote.uploaded.put(id, remote, length, chunk.ciphertext)
            }
            val done = dao.completeChunk(id, index, chunk.sha256, now())
            onProgress(done, totalCipher)
        }
        return Step.CONTINUE
    }

    private suspend fun openSession(id: Ulid, totalCipher: Long): String {
        val existing = sessions.get(id)?.takeIf { url ->
            tus.isUploadUrl(url).also { valid ->
                if (!valid) SafeLogger.w(TAG) { "discarding an unreadable upload session; restarting the upload" }
            }
        }
        if (existing != null) {
            try {
                val info = tus.head(existing)
                if (info.length == totalCipher) {
                    reconcile(id, info.offset, totalCipher)
                    return existing
                }
                runCatching { tus.terminate(existing) }
            } catch (e: TusException) {
                if (!e.isGone) throw e
            }
        }
        return restartSession(id, totalCipher)
    }

    private suspend fun restartSession(id: Ulid, totalCipher: Long): String {
        val url = tus.create(totalCipher)
        sessions.put(id, url)
        reconcile(id, 0, totalCipher)
        return url
    }

    /** Aligns the ledger with the server: chunks below the server offset are DONE, everything above is PENDING. */
    private suspend fun reconcile(id: Ulid, serverOffset: Long, totalCipher: Long) {
        val acked = UploadProgress.completedChunks(serverOffset, totalCipher)
        for (row in dao.chunks(id)) {
            val shouldBeDone = row.chunkIndex < acked
            if (shouldBeDone && row.state != ChunkState.DONE) {
                dao.completeChunk(id, row.chunkIndex, null, now())
            } else if (!shouldBeDone && row.state != ChunkState.PENDING && row.state != ChunkState.FAILED) {
                dao.markChunk(id, row.chunkIndex, ChunkState.PENDING, null, now())
            }
        }
        dao.updateTransfer(id, TransferState.UPLOADING, dao.doneBytes(id), now())
    }

    /** Chunk digests for the manifest; chunks acknowledged only via HEAD are re-encrypted to recover theirs. */
    private suspend fun finalHashes(id: Ulid, raf: RandomAccessFile, key: ByteArray, length: Long, total: Long): List<ByteArray> =
        dao.chunks(id).map { row ->
            row.sha256?.toByteArray() ?: encrypt(raf, key, row.chunkIndex.toLong(), length, total).sha256.also { sha ->
                dao.markChunk(id, row.chunkIndex, ChunkState.DONE, sha, now())
            }
        }

    private fun encrypt(raf: RandomAccessFile, key: ByteArray, index: Long, length: Long, total: Long): EncryptedChunk {
        val size = MediaChunking.plaintextChunkSize(index, length)
        val plaintext = ByteArray(size)
        raf.seek(index * MediaChunking.PLAINTEXT_CHUNK)
        raf.readFully(plaintext)
        return try {
            cipher.encryptChunk(key, index, total, plaintext)
        } finally {
            plaintext.wipe()
        }
    }

    private suspend fun dedupCandidate(entity: AttachmentEntity, sha: ByteArray, length: Long): AttachmentEntity? =
        dao.findUploadedBySha256(sha)?.takeIf {
            it.id != entity.id && it.transferState == TransferState.UPLOADED && it.mediaKey != null && it.sizeBytes == length &&
                it.totalChunks > 0 && MediaRetention.isReusable(it.remoteId, clock.nowMillis())
        }

    private suspend fun adoptDuplicate(entity: AttachmentEntity, original: AttachmentEntity, sha: ByteArray): UploadedMedia {
        val chunks = dao.chunks(original.id)
        if (chunks.size != original.totalChunks || chunks.any { it.sha256 == null }) {
            throw MediaUploadException("dedup source ledger incomplete", permanent = false)
        }
        val adopted = entity.copy(
            mediaKey = original.mediaKey,
            sha256 = sha.toImmutableBytes(),
            sizeBytes = original.sizeBytes,
            updatedAt = now(),
        )
        dao.upsert(adopted)
        dao.prepareChunks(entity.id, MediaChunking.ciphertextLength(original.sizeBytes), MediaChunking.WIRE_CHUNK, now())
        chunks.forEach { dao.completeChunk(entity.id, it.chunkIndex, it.sha256?.toByteArray(), now()) }
        dao.setRemote(entity.id, checkNotNull(original.remoteId), TransferState.UPLOADED, now())
        SafeLogger.i(TAG) { "upload deduplicated against an existing object" }
        return finished(checkNotNull(dao.get(entity.id)), deduplicated = true)
    }

    private suspend fun finished(entity: AttachmentEntity, deduplicated: Boolean): UploadedMedia {
        val chunks = dao.chunks(entity.id)
        return UploadedMedia(
            attachmentId = entity.id,
            mediaId = checkNotNull(entity.remoteId),
            mediaKey = checkNotNull(entity.mediaKey).toByteArray(),
            plaintextSha256 = checkNotNull(entity.sha256).toByteArray(),
            plaintextSize = entity.sizeBytes,
            chunkCount = chunks.size,
            chunkHashes = chunks.map { checkNotNull(it.sha256).toByteArray() },
            deduplicated = deduplicated,
        )
    }

    private fun sha256(file: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(HASH_BUFFER)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest()
    }

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    private companion object {
        const val TAG = "MediaUploader"
        const val INTERACTIVE_LIMIT = 1_024L
        const val BATCH = 32
        const val HASH_BUFFER = 256 * 1024
    }
}
