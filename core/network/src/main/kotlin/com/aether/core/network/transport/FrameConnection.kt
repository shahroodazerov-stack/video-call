package com.aether.core.network.transport

import java.io.IOException
import kotlinx.coroutines.channels.ReceiveChannel

/** Physical transport carrying one relay session. */
enum class TransportKind {
    /** `POST /v1/relay/stream` as a full-duplex HTTP/3 (QUIC) bidirectional stream via Cronet. */
    HTTP3_STREAM,

    /** `GET /v1/relay/ws` WebSocket over TLS 1.3 on port 443 via OkHttp. */
    WEBSOCKET,

    /** In-process or test transport. */
    LOCAL,
}

/**
 * A connected, ordered, reliable pipe of *codec frames* (Phase 006 header byte + payload). Transports add their own
 * outer framing: one binary WebSocket message per frame, or a uvarint length prefix on the HTTP/3 stream — exactly
 * as the Go relay (`backend/internal/relay/conn.go`) expects.
 */
interface FrameConnection {
    val kind: TransportKind

    /** The stream connector may fall back to HTTP/2. Do not infer QUIC from the connector alone. */
    val negotiatedProtocol: String get() = kind.name

    /** The native dedicated QUIC stream keeps retransmitting a queued write until session loss. */
    val dedicatedQuic: Boolean get() = false

    /** True when this connection resumed an existing parked origin relay session across a blackout drop. */
    val resumed: Boolean get() = false

    /** A partial record is only a liveness hint for the bounded foreground heartbeat. */
    fun receivingRecord(windowMillis: Long): Boolean = false

    /** Frames from the server. Closes normally on orderly shutdown, or with the failure as its cause. */
    val incoming: ReceiveChannel<ByteArray>

    val isOpen: Boolean

    /** Sends one frame; safe to call concurrently. Throws [IOException] once the connection is broken. */
    suspend fun send(frame: ByteArray)

    fun close(reason: String)
}

/** Opens [FrameConnection]s of one [kind]. */
interface FrameConnector {
    val kind: TransportKind

    /** Connects and authenticates with [bearerToken]; suspends until the server accepted the session. */
    suspend fun connect(bearerToken: String): FrameConnection
}

open class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The server rejected the credentials (HTTP 401): refresh the token instead of retrying blindly. */
class TransportUnauthorizedException(message: String) : TransportException(message)

/** This transport cannot be used on this device (no Cronet provider, QUIC blocked). */
class TransportUnavailableException(message: String, cause: Throwable? = null) : TransportException(message, cause)

/** Gateway paths and constants shared with `backend/internal/relay/http.go`. */
object RelayProtocol {
    const val WEBSOCKET_PATH = "v1/relay/ws"
    const val STREAM_PATH = "v1/relay/stream"
    const val SUBPROTOCOL = "aether.relay.v1"
    const val STREAM_CONTENT_TYPE = "application/vnd.aether.frames"

    /** `relay.MaxFrameSize`: one codec frame (header + body) in either direction. */
    const val MAX_FRAME_SIZE = 256 shl 10
}

/**
 * Wraps every relay [FrameConnector] before use. Unbound in release builds; debug builds bind the chaos
 * simulator (Phase 078) so developers can put the live app on a simulated 2G link.
 */
fun interface FrameConnectorDecorator {
    fun decorate(connector: FrameConnector): FrameConnector
}
