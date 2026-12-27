package com.aether.core.network.transport

import com.aether.core.common.log.SafeLogger
import com.aether.core.network.codec.LengthPrefixedReader
import com.aether.core.network.codec.WireFrameCodec
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.chromium.net.BidirectionalStream
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlResponseInfo

/**
 * Primary transport: `POST /v1/relay/stream` as one full-duplex Cronet [BidirectionalStream], carried over
 * HTTP/3 (QUIC) when the gateway's QUIC hint / Alt-Svc is known, so it benefits from 0-RTT resumption, no TCP
 * head-of-line blocking and QUIC connection migration across Wi-Fi ↔ cellular. Frames carry a 4-byte big-endian
 * length prefix ([WireFrameCodec.lengthPrefix]), as `backend/internal/relay` expects.
 */
class CronetStreamConnector(
    private val engine: suspend () -> CronetEngine?,
    apiBaseUrl: String,
    private val executor: Executor,
) : FrameConnector {
    override val kind = TransportKind.HTTP3_STREAM
    private val url = apiBaseUrl.trimEnd('/') + "/" + RelayProtocol.STREAM_PATH

    override suspend fun connect(bearerToken: String): FrameConnection {
        val cronet = engine() ?: throw TransportUnavailableException("Cronet is not available on this device")
        return suspendCancellableCoroutine { cont ->
            val connection = CronetStreamConnection(cont)
            val stream = cronet.newBidirectionalStreamBuilder(url, connection.callback, executor)
                .setHttpMethod("POST")
                .addHeader("Authorization", "Bearer $bearerToken")
                .addHeader("Content-Type", RelayProtocol.STREAM_CONTENT_TYPE)
                .setPriority(BidirectionalStream.Builder.STREAM_PRIORITY_HIGHEST)
                .delayRequestHeadersUntilFirstFlush(false)
                .build()
            connection.stream = stream
            cont.invokeOnCancellation { stream.cancel() }
            stream.start()
        }
    }
}

internal class CronetStreamConnection(
    private var connecting: CancellableContinuation<FrameConnection>?,
) : FrameConnection {
    override val kind = TransportKind.HTTP3_STREAM

    @Volatile
    override var negotiatedProtocol: String = "unknown"
        private set

    private val frames = Channel<ByteArray>(Channel.UNLIMITED)
    private val decoder = LengthPrefixedReader(RelayProtocol.MAX_FRAME_SIZE)
    private val open = AtomicBoolean(false)
    private val writeLock = Mutex()

    @Volatile
    private var pendingWrite: CompletableDeferred<Unit>? = null

    lateinit var stream: BidirectionalStream

    override val incoming: ReceiveChannel<ByteArray> get() = frames
    override val isOpen: Boolean get() = open.get()

    override suspend fun send(frame: ByteArray) = writeLock.withLock {
        if (!open.get()) throw TransportException("stream is closed")
        val done = CompletableDeferred<Unit>()
        pendingWrite = done
        require(frame.isNotEmpty() && frame.size <= RelayProtocol.MAX_FRAME_SIZE) { "frame size ${frame.size} out of range" }
        val encoded = WireFrameCodec.lengthPrefix(frame)
        val buffer = ByteBuffer.allocateDirect(encoded.size).put(encoded)
        buffer.flip()
        stream.write(buffer, false)
        stream.flush()
        done.await()
    }

    override fun close(reason: String) {
        if (open.getAndSet(false)) stream.cancel()
        frames.close()
        pendingWrite?.completeExceptionally(TransportException("stream closed: $reason"))
    }

    val callback = object : BidirectionalStream.Callback() {
        override fun onStreamReady(stream: BidirectionalStream) = Unit

        override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) {
            val cont = connecting ?: return
            connecting = null
            when (info.httpStatusCode) {
                HTTP_OK -> {
                    open.set(true)
                    negotiatedProtocol = info.negotiatedProtocol.orEmpty().ifBlank { "unknown" }
                    SafeLogger.i(TAG) { "relay stream open over ${info.negotiatedProtocol}" }
                    cont.resume(this@CronetStreamConnection)
                    stream.read(ByteBuffer.allocateDirect(READ_BUFFER))
                }
                HTTP_UNAUTHORIZED -> {
                    stream.cancel()
                    cont.resumeWithException(TransportUnauthorizedException("relay rejected the token"))
                }
                else -> {
                    stream.cancel()
                    cont.resumeWithException(TransportException("relay stream refused (${info.httpStatusCode})"))
                }
            }
        }

        override fun onReadCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) {
            buffer.flip()
            val chunk = ByteArray(buffer.remaining())
            buffer.get(chunk)
            try {
                decoder.feed(chunk).forEach { frames.trySend(it) }
            } catch (e: TransportException) {
                fail(e)
                stream.cancel()
                return
            }
            if (endOfStream) {
                open.set(false)
                frames.close()
                return
            }
            buffer.clear()
            stream.read(buffer)
        }

        override fun onWriteCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) {
            pendingWrite?.complete(Unit)
        }

        override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) {
            open.set(false)
            frames.close()
        }

        override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: CronetException) {
            fail(TransportException("relay stream failed: ${error.javaClass.simpleName}", error))
        }

        override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) {
            fail(TransportException("relay stream cancelled"))
        }
    }

    private fun fail(error: TransportException) {
        open.set(false)
        connecting?.let { cont ->
            connecting = null
            if (cont.isActive) cont.resumeWithException(error)
        }
        pendingWrite?.completeExceptionally(error)
        frames.close(error)
    }

    private companion object {
        const val TAG = "H3Transport"
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401
        const val READ_BUFFER = 32 * 1024
    }
}
