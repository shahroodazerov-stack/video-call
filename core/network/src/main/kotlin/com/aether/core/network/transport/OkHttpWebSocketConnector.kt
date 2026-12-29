package com.aether.core.network.transport

import com.aether.core.common.log.SafeLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Fallback transport: WebSocket over TLS 1.3 on port 443 (`wss://<gateway>/v1/relay/ws`, subprotocol
 * `aether.relay.v1`), one binary message per codec frame. Passes restrictive corporate/carrier firewalls that drop
 * UDP/QUIC. permessage-deflate is never negotiated: frames are already Zstd-dictionary compressed.
 */
class OkHttpWebSocketConnector(
    private val client: OkHttpClient,
    apiBaseUrl: String,
    private val initialBudgetMillis: Long? = null,
    private val scarce: () -> Boolean = { false },
) : FrameConnector {
    override val kind = TransportKind.WEBSOCKET

    private val url: String = apiBaseUrl.trimEnd('/').replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
        "/" + RelayProtocol.WEBSOCKET_PATH

    override suspend fun connect(bearerToken: String): FrameConnection = coroutineScope {
        val sockets = RelaySocketFactory(client.socketFactory, constrainedSetup = scarce())
        val guard = initialBudgetMillis?.let { budget ->
            launch {
                delay(SLOW_TCP_MS)
                val waiting = sockets.connecting()
                delay((budget - SLOW_TCP_MS).coerceAtLeast(0L))
                if (waiting.none { it.isConnected && !it.isClosed }) throw TransportException("relay setup timed out")
            }
        }
        try {
            open(bearerToken, sockets)
        } finally {
            guard?.cancel()
        }
    }

    private suspend fun open(bearerToken: String, sockets: RelaySocketFactory): FrameConnection = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $bearerToken")
            .header("Sec-WebSocket-Protocol", RelayProtocol.SUBPROTOCOL)
            .build()
        val connection = WebSocketFrameConnection { sockets.update(scarce()) }
        val listener = connection.listener(
            onOpen = { if (cont.isActive) cont.resume(connection) },
            onFailedBeforeOpen = { error -> if (cont.isActive) cont.resumeWithException(error) },
        )
        val socket = client.newBuilder().socketFactory(sockets).build().newWebSocket(request, listener)
        connection.socket = socket
        cont.invokeOnCancellation { socket.cancel() }
    }

    private companion object {
        const val SLOW_TCP_MS = 4_000L
    }
}

internal class WebSocketFrameConnection(private val beforeSend: () -> Unit = {}) : FrameConnection {
    override val kind = TransportKind.WEBSOCKET
    private val frames = Channel<ByteArray>(Channel.UNLIMITED)
    private val open = AtomicBoolean(false)

    @Volatile
    lateinit var socket: WebSocket

    override val incoming: ReceiveChannel<ByteArray> get() = frames
    override val isOpen: Boolean get() = open.get()

    override suspend fun send(frame: ByteArray) {
        require(frame.size <= RelayProtocol.MAX_FRAME_SIZE) { "frame exceeds the relay limit" }
        beforeSend()
        if (!open.get() || !socket.send(frame.toByteString())) throw TransportException("websocket is closed")
    }

    override fun close(reason: String) {
        if (open.getAndSet(false)) socket.close(NORMAL_CLOSURE, reason.take(MAX_REASON))
        frames.close()
    }

    fun listener(onOpen: () -> Unit, onFailedBeforeOpen: (TransportException) -> Unit) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val protocol = response.header("Sec-WebSocket-Protocol")
            if (protocol != RelayProtocol.SUBPROTOCOL) {
                webSocket.cancel()
                onFailedBeforeOpen(TransportException("server did not accept ${RelayProtocol.SUBPROTOCOL}"))
                return
            }
            open.set(true)
            onOpen()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            frames.trySend(bytes.toByteArray())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            fail(TransportException("relay text frames are not supported"))
            webSocket.cancel()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            open.set(false)
            frames.close(if (code == NORMAL_CLOSURE) null else TransportException("closed by server ($code)"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val error = when (response?.code) {
                HTTP_UNAUTHORIZED -> TransportUnauthorizedException("relay rejected the token")
                else -> TransportException("websocket failed: ${t.javaClass.simpleName}", t)
            }
            response?.close()
            if (!open.get()) onFailedBeforeOpen(error)
            fail(error)
        }

        private fun fail(error: TransportException) {
            open.set(false)
            frames.close(error)
            SafeLogger.d(TAG) { "websocket closed: ${error.message}" }
        }
    }

    private companion object {
        const val TAG = "WsTransport"
        const val NORMAL_CLOSURE = 1000
        const val HTTP_UNAUTHORIZED = 401
        const val MAX_REASON = 100
    }
}
