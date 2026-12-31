package com.aether.core.media.transfer.tus

import com.aether.core.media.transfer.MediaTransferApi
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InlineDownloadTest {
    private fun client(size: Int, offer: Boolean = true, legacy: Boolean = false, link: String = "https://example.org/file"): TusClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals(if (offer) "inline-v1" else null, chain.request().header("Aether-Object"))
            val reply = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            if (legacy) {
                reply.body("""{"url":"$link","expires_at":12}""".toResponseBody())
            } else {
                reply.header("Aether-Object", "inline-v1")
                    .header("Content-Type", "application/octet-stream")
                    .body(ByteArray(size).toResponseBody("application/octet-stream".toMediaType()))
            }
            reply.build()
        }.build()
        return TusClient(object : MediaTransferApi {
            override val baseUrl = "https://example.org"
            override val authenticatedClient = http
            override val downloadClient = http
        })
    }

    @Test
    fun inlineRequiresExactNegotiatedSize() {
        val grant = client(1024).downloadGrant("test", 1024) as DownloadGrant.Inline
        assertArrayEquals(ByteArray(1024), grant.ciphertext)
        for (size in listOf(1, 3)) {
            assertThrows(IOException::class.java) { client(size).downloadGrant("test", 2) }
        }
        assertThrows(IOException::class.java) { client(1025, offer = false).downloadGrant("test", 1025) }
        assertThrows(IOException::class.java) { client(2, offer = false).signDownloadUrl("test") }
    }

    @Test
    fun oldServerCanReturnSignedUrl() {
        val grant = client(0, legacy = true).downloadGrant("test", 2) as DownloadGrant.Signed
        assertEquals(SignedMediaUrl("https://example.org/file", 12), grant.link)
    }

    @Test
    fun aRelativeSignedUrlBelongsToTheGatewayItCameFrom() {
        val link = client(0, offer = false, legacy = true, link = "/v1/media/test?exp=12&sig=a").signDownloadUrl("test")
        assertEquals("https://example.org/v1/media/test?exp=12&sig=a", link.url)
    }
}
