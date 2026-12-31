package com.aether.core.media.transfer.tus

import com.aether.core.media.transfer.MediaTransferApi
import java.io.IOException
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** A non-2xx tus/media response. [status] 460 = chunk checksum mismatch, 409 = offset conflict, 404/410 = gone. */
class TusException(val status: Int, val code: String?, message: String, val serverOffset: Long? = null) : IOException(message) {
    val isChecksumMismatch: Boolean get() = status == STATUS_CHECKSUM_MISMATCH
    val isOffsetConflict: Boolean get() = status == 409
    val isGone: Boolean get() = status == 404 || status == 410

    /** Client errors other than the recoverable ones above will not succeed on retry. */
    val isPermanent: Boolean get() = status in 400..499 && !isChecksumMismatch && !isOffsetConflict && status != 408 && status != 429

    companion object {
        const val STATUS_CHECKSUM_MISMATCH = 460
    }
}

data class TusUploadInfo(val offset: Long, val length: Long)

data class SignedMediaUrl(val url: String, val expiresAtEpochSeconds: Long)

internal sealed interface DownloadGrant {
    class Signed(val link: SignedMediaUrl) : DownloadGrant
    class Inline(val ciphertext: ByteArray) : DownloadGrant
}

/**
 * tus 1.0.0 client matching `backend/internal/media/tus.go` exactly: creation with `Upload-Length` (no deferred
 * length), one 64 KiB chunk per PATCH with `Content-Type: application/offset+octet-stream`, `Upload-Offset`, and
 * `Upload-Checksum: sha256 <base64>` on every chunk; HEAD for the authoritative offset; DELETE for termination.
 * Blocking calls: run on the IO dispatcher.
 */
@Singleton
class TusClient @Inject constructor(private val api: MediaTransferApi) {
    private val uploadsUrl: String get() = api.baseUrl.trimEnd('/') + "/v1/media/uploads"

    /**
     * Whether [url] can be an upload created by [create]: an absolute URL on the uploads endpoint's origin, below its
     * path. A persisted session that fails this (a torn or corrupted file) must be discarded, not sent to.
     */
    fun isUploadUrl(url: String): Boolean {
        val candidate = url.toHttpUrlOrNull() ?: return false
        val uploads = uploadsUrl.toHttpUrl()
        val prefix = uploads.encodedPath.trimEnd('/') + "/"
        return candidate.scheme == uploads.scheme && candidate.host == uploads.host && candidate.port == uploads.port &&
            candidate.encodedPath.startsWith(prefix) && candidate.encodedPath.length > prefix.length
    }

    /** Creates an upload of [length] ciphertext bytes and returns its absolute URL. */
    fun create(length: Long): String {
        val request = Request.Builder().url(uploadsUrl)
            .header(TUS_RESUMABLE, TUS_VERSION)
            .header("Upload-Length", length.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()
        return execute(request) { response ->
            if (response.code != 201) throw error(response)
            val location = response.header("Location") ?: throw IOException("tus create: missing Location")
            uploadsUrl.toHttpUrl().resolve(location)?.toString() ?: throw IOException("tus create: bad Location")
        }
    }

    fun head(uploadUrl: String): TusUploadInfo {
        val request = Request.Builder().url(uploadUrl).header(TUS_RESUMABLE, TUS_VERSION).head().build()
        return execute(request) { response ->
            if (response.code != 200) throw error(response)
            TusUploadInfo(offset = response.longHeader("Upload-Offset"), length = response.longHeader("Upload-Length"))
        }
    }

    /** Sends one chunk at [offset]; returns the server's new offset. */
    fun patch(uploadUrl: String, offset: Long, chunk: ByteArray, sha256: ByteArray): Long {
        val request = Request.Builder().url(uploadUrl)
            .header(TUS_RESUMABLE, TUS_VERSION)
            .header("Upload-Offset", offset.toString())
            .header("Upload-Checksum", "sha256 " + Base64.getEncoder().encodeToString(sha256))
            .patch(chunk.toRequestBody(OFFSET_OCTETS))
            .build()
        return execute(request) { response ->
            if (response.code != 204) throw error(response)
            response.longHeader("Upload-Offset")
        }
    }

    internal suspend fun checkpoint(uploadUrl: String, chunk: ByteArray, digest: ByteArray, beforePart: suspend () -> Unit): Long? {
        require(isUploadUrl(uploadUrl))
        return CheckpointUpload { request -> api.authenticatedClient.newCall(request).execute() }
            .send(uploadUrl, chunk, digest, beforePart)
    }

    fun terminate(uploadUrl: String) {
        val request = Request.Builder().url(uploadUrl).header(TUS_RESUMABLE, TUS_VERSION).delete().build()
        execute(request) { response -> if (response.code != 204 && response.code != 404) throw error(response) }
    }

    /** Mints an ephemeral signed download URL for a completed object (`POST /v1/media/{id}/url`). */
    fun signDownloadUrl(mediaId: String): SignedMediaUrl = (downloadGrant(mediaId, 0L) as DownloadGrant.Signed).link

    internal fun downloadGrant(mediaId: String, inlineBytes: Long): DownloadGrant {
        val offer = inlineBytes in 1L..1024L
        val url = api.baseUrl.trimEnd('/') + "/v1/media/" + mediaId + "/url"
        val request = Request.Builder().url(url).post(ByteArray(0).toRequestBody(null))
            .apply { if (offer) header("Aether-Object", "inline-v1") }
            .build()
        return execute(request) { response ->
            if (response.code != 200) throw error(response)
            response.header("Aether-Object")?.let { mode ->
                if (!offer || mode != "inline-v1" || response.header("Content-Type") != "application/octet-stream") {
                    throw IOException("unexpected object response")
                }
                val source = response.body.source()
                val data = source.readByteArray(inlineBytes)
                if (!source.exhausted()) throw IOException("oversize object")
                return@execute DownloadGrant.Inline(data)
            }
            val body = response.body.string()
            val signed = FlatJson.string(body, "url") ?: throw IOException("bad signed URL response")
            // A private gateway answers with a path: it belongs to the address this request went to.
            val absolute = url.toHttpUrl().resolve(signed)?.toString() ?: throw IOException("bad signed URL response")
            DownloadGrant.Signed(SignedMediaUrl(absolute, FlatJson.long(body, "expires_at") ?: 0L))
        }
    }

    private inline fun <T> execute(request: Request, block: (Response) -> T): T =
        api.authenticatedClient.newCall(request).execute().use(block)

    private fun Response.longHeader(name: String): Long = header(name)?.toLongOrNull() ?: throw IOException("missing $name")

    private fun error(response: Response): TusException {
        val code = runCatching { FlatJson.string(response.body.string(), "code") }.getOrNull()
        return TusException(
            status = response.code,
            code = code,
            message = "tus ${response.request.method} → HTTP ${response.code}${code?.let { " ($it)" } ?: ""}",
            serverOffset = response.header("Upload-Offset")?.toLongOrNull(),
        )
    }

    companion object {
        const val TUS_RESUMABLE = "Tus-Resumable"
        const val TUS_VERSION = "1.0.0"
        private val OFFSET_OCTETS = "application/offset+octet-stream".toMediaType()
    }
}
