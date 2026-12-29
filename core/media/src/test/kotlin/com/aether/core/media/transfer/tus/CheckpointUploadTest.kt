package com.aether.core.media.transfer.tus

import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CheckpointUploadTest {
    private val bytes = ByteArray(1_055) { (it % 251).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    private val url = "https://example.invalid/media/upload"

    private fun response(request: Request, prefix: Int?, committed: Int): Response {
        val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (request.method == "HEAD") 200 else 204)
            .message("OK").body(ByteArray(0).toResponseBody())
            .header("Upload-Length", bytes.size.toString())
            .header("Upload-Offset", committed.toString())
        if (prefix != null) builder.header("Aether-Checkpoint", "v1").header("Aether-Prefix", prefix.toString())
        return builder.build()
    }

    @Test
    fun resumesAfterYieldAndReconcilesLostFinalResponse() {
        val stored = Buffer()
        val parts = mutableListOf<Int>()
        fun client() = CheckpointUpload { request ->
            assertEquals("sha256 " + Base64.getEncoder().encodeToString(digest), request.header("Aether-Object-Checksum"))
            if (request.method == "PATCH") {
                assertEquals(stored.size.toString(), request.header("Aether-Prefix"))
                assertEquals("0", request.header("Upload-Offset"))
                val body = checkNotNull(request.body)
                parts.add(body.contentLength().toInt())
                body.writeTo(stored)
            }
            val size = stored.size.toInt()
            if (size == bytes.size && request.method == "PATCH") throw IOException("lost response")
            response(request, size, if (size == bytes.size) size else 0)
        }
        assertThrows<IOException> {
            runBlocking {
                client().send(url, bytes, digest) {
                    if (stored.size > 0) throw IOException("yield")
                }
            }
        }
        assertEquals(listOf(512), parts)
        assertThrows<IOException> { runBlocking { client().send(url, bytes, digest) {} } }
        assertEquals(bytes.size.toLong(), runBlocking { client().send(url, bytes, digest) {} })
        assertEquals(listOf(512, 512, 31), parts)
        assertArrayEquals(bytes, stored.readByteArray())
    }

    @Test
    fun oldServerReceivesNoRange() {
        val client = CheckpointUpload {
            assertEquals("HEAD", it.method)
            response(it, null, 0)
        }
        assertNull(runBlocking { client.send(url, bytes, digest) {} })
    }

    @Test
    fun rejectsStalledPrefixPrematureCommitAndUncommittedTail() {
        for ((prefix, committed) in listOf(0 to 0, 0 to bytes.size, 1_024 to 0)) {
            val client = CheckpointUpload { response(it, prefix, if (it.method == "HEAD") 0 else committed) }
            assertThrows<IOException> { runBlocking { client.send(url, bytes, digest) {} } }
        }
    }
}
