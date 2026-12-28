package com.aether.core.media.transfer.download

import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SmallDownloadTest {
    @Test
    fun secondTimeoutEscapes() {
        var attempts = 0
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking {
                retrySmallDownload(1_024, {
                    attempts++
                    throw SocketTimeoutException()
                }) {
                    attempts++
                    throw it
                }
            }
        }
        assertEquals(2, attempts)
    }

    @Test
    fun largeObjectAndAuthenticationFailureDoNotRetry() {
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking { retrySmallDownload(1_025, { throw SocketTimeoutException() }) { error("unexpected retry") } }
        }
        assertThrows(MediaIntegrityException::class.java) {
            runBlocking { retrySmallDownload(500, { throw MediaIntegrityException("bad") }) { error("unexpected retry") } }
        }
    }

    @Test
    fun retryBudgetsAreLocal() {
        val client = OkHttpClient()
        val retry = client.slowDownload()
        assertEquals(listOf(Protocol.HTTP_1_1), retry.protocols)
        assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), client.protocols)
        assertEquals(90_000, retry.connectTimeoutMillis)
        assertEquals(240_000, retry.readTimeoutMillis)
        assertEquals(480_000, retry.callTimeoutMillis)
        assertSame(client.connectionPool, retry.connectionPool)
        assertEquals(client.certificatePinner, retry.certificatePinner)
        assertEquals(10_000, client.connectTimeoutMillis)
    }
}
