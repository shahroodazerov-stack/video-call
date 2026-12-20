package com.aether.core.network.codec

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import com.github.luben.zstd.ZstdDictCompress
import com.github.luben.zstd.ZstdDictDecompress
import com.github.luben.zstd.ZstdException

/** A frame could not be decoded (unknown codec/dictionary, corrupt or oversized zstd frame). */
class FrameCodecException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Protobuf payload codec with a pre-trained static Zstd dictionary (Phase 006). Compression always happens
 * before encryption: callers pass serialized `Content` plaintext (or unencrypted control frames).
 *
 * Dictionaries are loaded lazily from [source] on first use, so constructing this class never touches disk;
 * call [encode]/[decode] from an I/O or default dispatcher. Thread-safe: native contexts are per call and the
 * digested dictionaries are immutable and shared.
 */
class ZstdDictionaryCompressor(
    private val source: ZstdDictionarySource,
    private val currentVersion: Int = FrameHeader.DICT_CHAT_V1,
    private val level: Int = DEFAULT_LEVEL,
    private val maxDecodedBytes: Int = DEFAULT_MAX_DECODED,
) : AutoCloseable {

    private class Digested(val compress: ZstdDictCompress, val decompress: ZstdDictDecompress)

    private val lock = Any()
    private val digested = HashMap<Int, Digested?>()
    private var closed = false

    init {
        require(currentVersion in 1..FrameHeader.MAX_DICT_VERSION) { "dictionary version must be 1..15" }
    }

    /**
     * Frames [payload]: compressed with the current dictionary if it is > 48 bytes, does not look like random data
     * (see [looksIncompressible]) and shrinks; raw otherwise.
     */
    fun encode(payload: ByteArray): ByteArray {
        if (payload.size > FrameHeader.MIN_COMPRESS_SIZE && !looksIncompressible(payload)) {
            val dict = dictionary(currentVersion)
            if (dict != null) {
                val body = ZstdCompressCtx().use { ctx ->
                    ctx.setLevel(level)
                        .setMagicless(true)
                        .setDictID(false)
                        .setChecksum(false)
                        .setContentSize(true)
                        .loadDict(dict.compress)
                    ctx.compress(payload)
                }
                if (body.size < payload.size) {
                    return prepend(FrameHeader.of(FrameHeader.CODEC_ZSTD_DICT, currentVersion), body)
                }
            }
        }
        return prepend(FrameHeader.of(FrameHeader.CODEC_RAW, 0), payload)
    }

    /** Reverses [encode]. */
    fun decode(frame: ByteArray): ByteArray {
        if (frame.isEmpty()) throw FrameCodecException("empty frame")
        val header = frame[0]
        val version = FrameHeader.dictionaryVersion(header)
        return when (FrameHeader.codec(header)) {
            FrameHeader.CODEC_RAW -> {
                if (version != 0) throw FrameCodecException("raw frame with dictionary version $version")
                frame.copyOfRange(1, frame.size)
            }
            FrameHeader.CODEC_ZSTD_DICT -> decompress(frame, version)
            else -> throw FrameCodecException("unknown codec ${FrameHeader.codec(header)}")
        }
    }

    private fun decompress(frame: ByteArray, version: Int): ByteArray {
        val dict = dictionary(version) ?: throw FrameCodecException("unknown dictionary version $version")
        val bodyLength = frame.size - 1
        // Smallest magicless frame: descriptor + 1-byte content size + 3-byte block header.
        if (bodyLength < MIN_FRAME_BODY) throw FrameCodecException("truncated zstd frame")
        val size = Zstd.getFrameContentSize(frame, 1, bodyLength, true)
        if (size < 0) throw FrameCodecException("frame without a valid content size ($size)")
        if (size > maxDecodedBytes) throw FrameCodecException("decoded size $size exceeds $maxDecodedBytes")
        return try {
            ZstdDecompressCtx().use { ctx ->
                ctx.setMagicless(true).loadDict(dict.decompress)
                val out = ctx.decompress(frame, 1, bodyLength, size.toInt())
                if (out.size.toLong() != size) throw FrameCodecException("short frame: ${out.size} of $size bytes")
                out
            }
        } catch (e: ZstdException) {
            throw FrameCodecException("corrupt zstd frame", e)
        }
    }

    private fun dictionary(version: Int): Digested? = synchronized(lock) {
        check(!closed) { "compressor closed" }
        digested.getOrPut(version) {
            source.load(version)?.let { bytes -> Digested(ZstdDictCompress(bytes, level), ZstdDictDecompress(bytes)) }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            digested.values.forEach {
                it?.compress?.close()
                it?.decompress?.close()
            }
            digested.clear()
        }
    }

    private fun prepend(header: Byte, body: ByteArray): ByteArray {
        val out = ByteArray(body.size + 1)
        out[0] = header
        body.copyInto(out, 1)
        return out
    }

    companion object {
        /** libzstd level 19: on ~100-500 byte chat payloads it costs well under a millisecond. */
        const val DEFAULT_LEVEL = 19
        const val DEFAULT_MAX_DECODED = 4 shl 20
        private const val MIN_FRAME_BODY = 5
        private const val ENTROPY_SAMPLE = 1024
        private const val RANDOM_LIKENESS = 0.9

        /**
         * Whether [payload] is (almost) uniformly random, as a transport frame wrapping ciphertext is, so zstd cannot
         * shrink it. Compares the distinct byte values in the first KiB with what random bytes of that length show
         * (`256·(1−(255/256)ⁿ)`); structured or text payloads use markedly fewer. Skipping level-19 compression of
         * such frames saves CPU and battery on every send without changing any frame that would have shrunk in
         * practice. Same rule as the Rust gateway's codec.
         */
        fun looksIncompressible(payload: ByteArray): Boolean {
            val n = minOf(payload.size, ENTROPY_SAMPLE)
            val seen = LongArray(4)
            for (i in 0 until n) {
                val b = payload[i].toInt() and 0xff
                seen[b ushr 6] = seen[b ushr 6] or (1L shl (b and 63))
            }
            val distinct = seen.sumOf { java.lang.Long.bitCount(it) }
            val expected = 256.0 * (1.0 - Math.pow(255.0 / 256.0, n.toDouble()))
            return distinct >= RANDOM_LIKENESS * expected
        }
    }
}
