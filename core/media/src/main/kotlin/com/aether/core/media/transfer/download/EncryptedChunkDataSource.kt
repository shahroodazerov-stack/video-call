package com.aether.core.media.transfer.download

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.aether.core.common.wipe
import com.aether.core.media.transfer.MediaChunking
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject

/**
 * Phase 125 — Media3 [DataSource] over 64 KB end-to-end encrypted chunks. `open` resolves the attachment (no bytes
 * fetched); each `read` downloads (Range), caches and decrypts only the chunk covering the current position, so
 * playback starts after the first chunk and a seek costs exactly one chunk fetch. Plaintext never touches disk.
 */
@OptIn(UnstableApi::class)
class EncryptedChunkDataSource(
    private val resolver: EncryptedMediaResolver,
    private val reader: EncryptedChunkReader,
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var spec: EncryptedMediaSpec? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var chunkIndex = -1L
    private var chunk: ByteArray? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val resolved = try {
            resolver.resolve(dataSpec.uri)
        } catch (e: FileNotFoundException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        }
        if (dataSpec.position > resolved.plaintextLength) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        uri = dataSpec.uri
        spec = resolved
        position = dataSpec.position
        bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            resolved.plaintextLength - position
        } else {
            minOf(dataSpec.length, resolved.plaintextLength - position)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val s = checkNotNull(spec) { "not opened" }
        val index = position / MediaChunking.PLAINTEXT_CHUNK
        val plaintext = chunkFor(s, index)
        val within = (position - index * MediaChunking.PLAINTEXT_CHUNK).toInt()
        val n = minOf(length.toLong(), bytesRemaining, (plaintext.size - within).toLong()).toInt()
        if (n <= 0) return C.RESULT_END_OF_INPUT
        System.arraycopy(plaintext, within, buffer, offset, n)
        position += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    private fun chunkFor(s: EncryptedMediaSpec, index: Long): ByteArray {
        chunk?.let { if (chunkIndex == index) return it }
        chunk?.wipe()
        chunk = null
        val pt = try {
            reader.read(s, index)
        } catch (e: MediaIntegrityException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        } catch (e: IOException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        }
        chunk = pt
        chunkIndex = index
        return pt
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        chunk?.wipe()
        chunk = null
        chunkIndex = -1
        spec?.mediaKey?.wipe()
        spec = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /** Hilt-injectable factory; pass to `DefaultMediaSourceFactory(factory)` / `ProgressiveMediaSource.Factory`. */
    class Factory @Inject constructor(
        private val resolver: EncryptedMediaResolver,
        private val reader: EncryptedChunkReader,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = EncryptedChunkDataSource(resolver, reader)
    }
}
