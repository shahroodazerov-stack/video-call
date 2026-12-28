package com.aether.core.media.transfer.download

import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.media.transfer.MediaChunking
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** A chunk failed authentication twice (fresh download included): the object is corrupt or was tampered with. */
class MediaIntegrityException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The server no longer has the object (uploads expire after 30 days): retrying cannot help. */
class MediaUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Cache-first chunk access: ciphertext from [EncryptedChunkStore] or the network ([ChunkFetcher]), then AES-GCM
 * decryption bound to the chunk index and count. A cached chunk that fails authentication is discarded and fetched
 * again once before giving up.
 */
@Singleton
class EncryptedChunkReader @Inject constructor(
    private val fetcher: ChunkFetcher,
    private val store: EncryptedChunkStore,
) {
    private val cipher = MediaChunking.cipher()

    /** @return plaintext of chunk [index]; the caller owns (and should wipe) the array. */
    fun read(spec: EncryptedMediaSpec, index: Long): ByteArray {
        val total = spec.chunkCount
        val cipherLength = MediaChunking.ciphertextLength(spec.plaintextLength)
        var fromCache = true
        var ciphertext = store.get(spec.mediaId, index) ?: run {
            fromCache = false
            fetcher.fetch(spec.mediaId, index, total, cipherLength).also { store.put(spec.mediaId, index, it) }
        }
        repeat(2) { attempt ->
            try {
                return cipher.decryptChunk(spec.mediaKey, index, total, ciphertext)
            } catch (e: InvalidMessageException) {
                store.remove(spec.mediaId, index)
                if (attempt == 1 || !fromCache) throw MediaIntegrityException("chunk $index failed authentication", e)
                SafeLogger.w(TAG) { "cached chunk failed authentication; refetching" }
                ciphertext = fetcher.fetch(spec.mediaId, index, total, cipherLength).also { store.put(spec.mediaId, index, it) }
                fromCache = false
            }
        }
        throw MediaIntegrityException("unreachable")
    }

    internal suspend fun download(spec: EncryptedMediaSpec, index: Long, copy: ByteArray? = null): ByteArray {
        if (copy != null && index == 0L && spec.chunkCount == 1L &&
            copy.size.toLong() == MediaChunking.ciphertextLength(spec.plaintextLength)
        ) {
            try {
                return cipher.decryptChunk(spec.mediaKey, index, 1L, copy)
            } catch (_: InvalidMessageException) {
                // A bad optional copy must never populate the authenticated cache or suppress the ordinary download.
            }
        }
        return retrySmallDownload(spec.plaintextLength, { read(spec, index) }) { timeout ->
            val retry = fetcher.afterTimeout() ?: throw timeout
            EncryptedChunkReader(retry, store).read(spec, index)
        }
    }

    /** Ensures chunk [index] is cached (prefetch) without decrypting it. */
    fun prefetch(spec: EncryptedMediaSpec, index: Long) {
        if (store.has(spec.mediaId, index)) return
        val bytes = fetcher.fetch(spec.mediaId, index, spec.chunkCount, MediaChunking.ciphertextLength(spec.plaintextLength))
        store.put(spec.mediaId, index, bytes)
    }

    private companion object {
        const val TAG = "ChunkReader"
    }
}
