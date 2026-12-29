package com.aether.core.media.transfer.download

import com.aether.core.common.time.Clock
import com.aether.core.media.transfer.MediaChunking
import com.aether.core.media.transfer.MediaTransferApi
import com.aether.core.media.transfer.tus.DownloadGrant
import com.aether.core.media.transfer.tus.SignedMediaUrl
import com.aether.core.media.transfer.tus.TusClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Request

/** Fetches one 64 KiB ciphertext chunk of a remote object. Blocking. */
fun interface ChunkFetcher {
    /** Optional one-shot fallback for an explicit small download. Never used for prefetch. */
    fun afterTimeout(): ChunkFetcher? = null

    fun fetch(mediaId: String, index: Long, chunkCount: Long, ciphertextLength: Long): ByteArray
}

/**
 * Ranged chunk fetcher against `GET /v1/media/{id}?exp=&sig=`: one `Range: bytes=a-b` request per 64 KiB wire chunk.
 * Signed URLs are minted once per object and reused until 30 s before expiry; a 403/410 re-mints once.
 */
@Singleton
class RangeChunkFetcher @Inject constructor(
    private val api: MediaTransferApi,
    private val tus: TusClient,
    private val clock: Clock,
) : ChunkFetcher {
    private val urls = ConcurrentHashMap<String, SignedMediaUrl>()

    override fun afterTimeout(): ChunkFetcher {
        val backing = api
        val retry = object : MediaTransferApi by backing {
            override val authenticatedClient = backing.authenticatedClient.slowDownload()
            override val downloadClient = backing.downloadClient.slowDownload()
        }
        return RangeChunkFetcher(retry, TusClient(retry), clock)
    }

    override fun fetch(mediaId: String, index: Long, chunkCount: Long, ciphertextLength: Long): ByteArray {
        require(index in 0 until chunkCount) { "chunk out of range" }
        val start = MediaChunking.wireOffset(index)
        val end = minOf(start + MediaChunking.WIRE_CHUNK, ciphertextLength) - 1
        repeat(2) { attempt ->
            val inlineBytes = if (chunkCount == 1L) ciphertextLength else 0L
            val url = when (val grant = grant(mediaId, inlineBytes, forceRefresh = attempt > 0)) {
                is DownloadGrant.Inline -> return grant.ciphertext.also { checkSize(it, end - start + 1) }
                is DownloadGrant.Signed -> grant.link.url
            }
            val request = Request.Builder().url(url).header("Range", "bytes=$start-$end").build()
            api.downloadClient.newCall(request).execute().use { response ->
                when (response.code) {
                    206 -> return response.body.bytes().also { checkSize(it, end - start + 1) }
                    // A server without Range support: cut the chunk out of the full body.
                    200 -> return response.body.bytes().let { all ->
                        if (all.size.toLong() < end + 1) throw IOException("short body")
                        all.copyOfRange(start.toInt(), end.toInt() + 1)
                    }
                    403, 410 -> urls.remove(mediaId)
                    else -> throw IOException("chunk download HTTP ${response.code}")
                }
            }
        }
        throw IOException("signed URL rejected")
    }

    private fun checkSize(bytes: ByteArray, expected: Long) {
        if (bytes.size.toLong() != expected) throw IOException("chunk size ${bytes.size} != $expected")
    }

    private fun grant(mediaId: String, inlineBytes: Long, forceRefresh: Boolean): DownloadGrant {
        val nowSeconds = clock.nowMillis() / 1000
        val cached = urls[mediaId]
        val fresh = cached != null && (cached.expiresAtEpochSeconds == 0L || cached.expiresAtEpochSeconds - nowSeconds > MARGIN_SECONDS)
        if (!forceRefresh && fresh) return DownloadGrant.Signed(checkNotNull(cached))
        return tus.downloadGrant(mediaId, inlineBytes).also {
            if (it is DownloadGrant.Signed) urls[mediaId] = it.link
        }
    }

    private companion object {
        const val MARGIN_SECONDS = 30
    }
}
