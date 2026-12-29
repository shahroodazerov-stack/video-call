package com.aether.core.network.codec

import com.aether.core.network.transport.RelayFrameCodec
import com.aether.core.network.transport.TransportException
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.ServerFrame
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.MessageLite
import java.nio.ByteBuffer

/** Byte accounting of one encoded/decoded frame (raw protobuf vs on-the-wire codec frame), for Phase 075. */
fun interface WireStatsListener {
    fun onFrame(outbound: Boolean, rawBytes: Int, wireBytes: Int)
}

/**
 * Phase 064 — the Protobuf + Zstd dictionary wire codec.
 *
 * Codec frame (bit-for-bit the Go relay's `backend/internal/codec`):
 * ```
 * [1 byte: codec << 4 | dictionary version][body: protobuf, or magicless zstd frame with chat_v1.zdict]
 * ```
 * Payloads larger than 48 bytes are compressed whenever that makes them smaller.
 *
 * Every byte stream (the HTTP/3 / HTTP/2 relay stream, Nearby mesh, the chaos socket harness) uses the spec's fixed
 * 4-byte big-endian length prefix ([encodeLengthPrefixed] / [LengthPrefixedReader]), bit-for-bit the gateway's
 * `relay.AppendFrame`. WebSocket carries one codec frame per message and needs no prefix.
 */
class WireFrameCodec(
    private val compressor: ZstdDictionaryCompressor,
    private val stats: WireStatsListener?,
    private val compact: CompactRelayCodec,
    private val compactEnabled: () -> Boolean,
) : RelayFrameCodec {
    constructor(
        compressor: ZstdDictionaryCompressor,
        stats: WireStatsListener? = null,
    ) : this(compressor, stats, CompactRelayCodec(), { false })
    /** Serializes [message] into one codec frame. */
    fun encode(message: MessageLite): ByteArray {
        val raw = message.toByteArray()
        val frame = compressor.encode(raw)
        stats?.onFrame(outbound = true, rawBytes = raw.size, wireBytes = frame.size)
        return frame
    }

    /** Decodes a codec frame into its protobuf payload bytes. */
    fun decodePayload(frame: ByteArray): ByteArray {
        val raw = try {
            compressor.decode(frame)
        } catch (e: FrameCodecException) {
            throw TransportException("undecodable frame", e)
        }
        stats?.onFrame(outbound = false, rawBytes = raw.size, wireBytes = frame.size)
        return raw
    }

    override fun encodeClient(frame: ClientFrame): ByteArray {
        if (compactEnabled()) {
            val encoded = compact.encodeClient(frame)
            if (encoded != null) {
                stats?.onFrame(outbound = true, rawBytes = frame.serializedSize, wireBytes = encoded.size)
                return encoded
            }
        }
        return encode(frame)
    }

    override fun decodeServer(frame: ByteArray): ServerFrame {
        if (frame.isNotEmpty() && frame[0] == FrameHeader.HEADER_COMPACT_V1) {
            val parsed = compact.decodeServer(frame) ?: throw TransportException("malformed compact server frame")
            stats?.onFrame(outbound = false, rawBytes = parsed.serializedSize, wireBytes = frame.size)
            return parsed
        }
        return parse(frame, ServerFrame::parseFrom)
    }

    override fun resetSession() {
        compact.reset()
    }

    /** Server-side decoding of client frames (in-process gateways, tests, local mesh peers). */
    fun decodeClient(frame: ByteArray): ClientFrame {
        if (frame.isNotEmpty() && frame[0] == FrameHeader.HEADER_COMPACT_V1) {
            return compact.decodeClient(frame) ?: throw TransportException("malformed compact client frame")
        }
        return parse(frame, ClientFrame::parseFrom)
    }

    private inline fun <T> parse(frame: ByteArray, parser: (ByteArray) -> T): T = try {
        parser(decodePayload(frame))
    } catch (e: InvalidProtocolBufferException) {
        throw TransportException("malformed protobuf frame", e)
    }

    /** `[4-byte big-endian length][codec frame]`. */
    fun encodeLengthPrefixed(message: MessageLite): ByteArray = lengthPrefix(encode(message))

    companion object {
        const val LENGTH_PREFIX_BYTES = 4

        fun lengthPrefix(frame: ByteArray): ByteArray =
            ByteBuffer.allocate(LENGTH_PREFIX_BYTES + frame.size).putInt(frame.size).put(frame).array()
    }
}

/** Incremental reader of `[4-byte big-endian length][codec frame]` streams; tolerates arbitrary chunking. */
class LengthPrefixedReader(private val maxFrame: Int = DEFAULT_MAX_FRAME) {
    private val header = ByteArray(WireFrameCodec.LENGTH_PREFIX_BYTES)
    private var headerFilled = 0
    private var frame: ByteArray? = null
    private var filled = 0

    fun feed(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = offset
        val end = offset + count
        while (i < end) {
            val current = frame
            if (current == null) {
                header[headerFilled++] = bytes[i++]
                if (headerFilled == header.size) {
                    val length = ByteBuffer.wrap(header).int
                    if (length <= 0 || length > maxFrame) throw TransportException("frame length $length out of range")
                    frame = ByteArray(length)
                    filled = 0
                    headerFilled = 0
                }
            } else {
                val n = minOf(end - i, current.size - filled)
                System.arraycopy(bytes, i, current, filled, n)
                filled += n
                i += n
                if (filled == current.size) {
                    out += current
                    frame = null
                }
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_MAX_FRAME = 256 shl 10
    }
}
