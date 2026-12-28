package com.aether.core.media.transfer.tus

import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** A negotiated transport extension for one immutable ciphertext chunk. Only the final offset commits it. */
internal class CheckpointUpload(private val execute: (Request) -> Response) {
    suspend fun send(
        url: String,
        ciphertext: ByteArray,
        digest: ByteArray,
        beforePart: suspend () -> Unit,
    ): Long? {
        require(ciphertext.size in 1..MAX_CHUNK)
        val length = ciphertext.size.toLong()
        val base = Request.Builder().url(url)
            .header(TusClient.TUS_RESUMABLE, TusClient.TUS_VERSION)
            .header(VERSION, "v1")
            .header("Aether-Object-Checksum", checksum(digest))
        var offset = execute(base.head().build()).use { response ->
            requireStatus(response, HTTP_OK)
            val committed = response.header(OFFSET)?.toLongOrNull()
            if (response.header("Upload-Length")?.toLongOrNull() != length) throw IOException("upload length changed")
            if (committed == length) return length
            if (committed != 0L) throw IOException("invalid committed offset")
            if (response.header(VERSION) != "v1") return null
            response.header(PREFIX)?.toIntOrNull()?.takeIf { it in ciphertext.indices }
                ?: throw IOException("invalid checkpoint position")
        }
        while (offset < ciphertext.size) {
            currentCoroutineContext().ensureActive()
            beforePart()
            val end = minOf(offset + PART_SIZE, ciphertext.size)
            val bytes = ciphertext.copyOfRange(offset, end)
            val request = base.header(OFFSET, "0")
                .header(PREFIX, offset.toString())
                .header("Upload-Checksum", checksum(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .patch(bytes.toRequestBody(OCTETS))
                .build()
            execute(request).use { response ->
                requireStatus(response, HTTP_NO_CONTENT)
                val committed = response.header(OFFSET)?.toLongOrNull()
                if (end == ciphertext.size) {
                    if (committed != length) throw IOException("missing final object acknowledgement")
                } else if (committed != 0L || response.header(VERSION) != "v1" || response.header(PREFIX)?.toIntOrNull() != end) {
                    throw IOException("missing prefix acknowledgement")
                }
            }
            offset = end
        }
        return length
    }

    private fun requireStatus(response: Response, expected: Int) {
        if (response.code != expected) throw TusException(response.code, null, "checkpoint HTTP ${response.code}")
    }

    private fun checksum(bytes: ByteArray): String = "sha256 " + Base64.getEncoder().encodeToString(bytes)

    private companion object {
        const val MAX_CHUNK = 65_536
        const val PART_SIZE = 512
        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val VERSION = "Aether-Checkpoint"
        const val OFFSET = "Upload-Offset"
        const val PREFIX = "Aether-Prefix"
        val OCTETS = "application/offset+octet-stream".toMediaType()
    }
}
