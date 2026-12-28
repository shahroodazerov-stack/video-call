package com.aether.core.media.transfer.download

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Protocol

private const val SMALL_OBJECT_BYTES = 1_024L
private const val RETRY_PAUSE_MS = 2_000L
private const val CONNECT_SECONDS = 90L
private const val READ_SECONDS = 240L
private const val CALL_SECONDS = 480L

/** Retry a single small object once, after a socket timeout. No retry for bad data or HTTP failures. */
internal suspend fun retrySmallDownload(
    size: Long,
    first: () -> ByteArray,
    retry: (SocketTimeoutException) -> ByteArray,
): ByteArray = try {
    first()
} catch (timeout: SocketTimeoutException) {
    if (size !in 1..SMALL_OBJECT_BYTES) throw timeout
    delay(RETRY_PAUSE_MS)
    currentCoroutineContext().ensureActive()
    retry(timeout)
}

// Each client retains its own origin, trust configuration, credentials policy and connection pool.
internal fun OkHttpClient.slowDownload(): OkHttpClient = newBuilder()
    .apply {
        // A new H2 connection requires a SETTINGS exchange and idle ping
        // responses. Avoid those on this single-object recovery request only.
        if (Protocol.HTTP_1_1 in this@slowDownload.protocols) protocols(listOf(Protocol.HTTP_1_1))
    }
    .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
    .readTimeout(READ_SECONDS, TimeUnit.SECONDS)
    .writeTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
    .callTimeout(CALL_SECONDS, TimeUnit.SECONDS)
    .build()
