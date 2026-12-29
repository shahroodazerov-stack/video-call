package com.aether.core.network.codec

import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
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
 * call [encode]/[decode] from an I/O or default dispatcher. Thread-safe: native compression/decompression
 * contexts are reused through small bounded pools (eliminating per-frame JNI context churn) and released
 * automatically on [onTrimMemory] or [close].
 */
class ZstdDictionaryCompressor(
    private val source: ZstdDictionarySource,
    private val currentVersion: Int = FrameHeader.DICT_CHAT_V1,
    private val level: Int = DEFAULT_LEVEL,
    private val maxDecodedBytes: Int = DEFAULT_MAX_DECODED,
) : AutoCloseable, MemoryTrimmable {

    private class Digested(val compress: ZstdDictCompress, val decompress: ZstdDictDecompress)

    private class PooledCompress(val ctx: ZstdCompressCtx, var dictVersion: Int = -1)
    private class PooledDecompress(val ctx: ZstdDecompressCtx, var dictVersion: Int = -1)

    private val lock = Any()
    private val digested = HashMap<Int, Digested?>()
    private val compressPool = ArrayDeque<PooledCompress>(MAX_POOLED_CONTEXTS)
    private val decompressPool = ArrayDeque<PooledDecompress>(MAX_POOLED_CONTEXTS)
    private var closed = false
    private var contextsCreated = 0

    init {
        require(currentVersion in 1..FrameHeader.MAX_DICT_VERSION) { "dictionary version must be 1..15" }
        MemoryTrimRegistry.register(this)
    }

    /**
     * Frames [payload]: compressed with the current dictionary if it is > 48 bytes, does not look like random data
     * (see [looksIncompressible]) and shrinks; raw otherwise.
     */
    fun encode(payload: ByteArray): ByteArray {
        if (payload.size > FrameHeader.MIN_COMPRESS_SIZE && !looksIncompressible(payload)) {
            val dict = dictionary(currentVersion)
            if (dict != null) {
                val pooled = borrowCompressCtx()
                var retain = payload.size <= RETAIN_PAYLOAD_LIMIT
                val body = try {
                    if (pooled.dictVersion != currentVersion) {
                        pooled.ctx.reset()
                        pooled.ctx.setLevel(level)
                            .setMagicless(true)
                            .setDictID(false)
                            .setChecksum(false)
                            .setContentSize(true)
                            .loadDict(dict.compress)
                        pooled.dictVersion = currentVersion
                    }
                    pooled.ctx.compress(payload)
                } catch (e: RuntimeException) {
                    retain = false
                    throw e
                } finally {
                    returnCompressCtx(pooled, retain)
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
        val pooled = borrowDecompressCtx()
        var retain = size <= RETAIN_PAYLOAD_LIMIT
        return try {
            if (pooled.dictVersion != version) {
                pooled.ctx.reset()
                pooled.ctx.setMagicless(true).loadDict(dict.decompress)
                pooled.dictVersion = version
            }
            val out = pooled.ctx.decompress(frame, 1, bodyLength, size.toInt())
            if (out.size.toLong() != size) throw FrameCodecException("short frame: ${out.size} of $size bytes")
            out
        } catch (e: ZstdException) {
            retain = false
            throw FrameCodecException("corrupt zstd frame", e)
        } finally {
            returnDecompressCtx(pooled, retain)
        }
    }

    private fun borrowCompressCtx(): PooledCompress = synchronized(lock) {
        check(!closed) { "compressor closed" }
        compressPool.removeLastOrNull() ?: PooledCompress(ZstdCompressCtx()).also { contextsCreated++ }
    }

    private fun returnCompressCtx(pooled: PooledCompress, retain: Boolean) {
        val keep = synchronized(lock) {
            if (!closed && retain && compressPool.size < MAX_POOLED_CONTEXTS) {
                compressPool.addLast(pooled)
                true
            } else {
                false
            }
        }
        if (!keep) pooled.ctx.close()
    }

    private fun borrowDecompressCtx(): PooledDecompress = synchronized(lock) {
        check(!closed) { "compressor closed" }
        decompressPool.removeLastOrNull() ?: PooledDecompress(ZstdDecompressCtx()).also { contextsCreated++ }
    }

    private fun returnDecompressCtx(pooled: PooledDecompress, retain: Boolean) {
        val keep = synchronized(lock) {
            if (!closed && retain && decompressPool.size < MAX_POOLED_CONTEXTS) {
                decompressPool.addLast(pooled)
                true
            } else {
                false
            }
        }
        if (!keep) pooled.ctx.close()
    }

    /** Releases all idle native contexts back to the OS immediately without unloading the dictionary. */
    fun trimPools() {
        val toCloseCompress: List<PooledCompress>
        val toCloseDecompress: List<PooledDecompress>
        synchronized(lock) {
            toCloseCompress = compressPool.toList()
            toCloseDecompress = decompressPool.toList()
            compressPool.clear()
            decompressPool.clear()
        }
        toCloseCompress.forEach { it.ctx.close() }
        toCloseDecompress.forEach { it.ctx.close() }
    }

    override fun onTrimMemory(level: MemoryTrimLevel) {
        trimPools()
    }

    internal fun pooledContextCount(): Int = synchronized(lock) { compressPool.size + decompressPool.size }

    internal fun totalContextsCreated(): Int = synchronized(lock) { contextsCreated }

    private fun dictionary(version: Int): Digested? = synchronized(lock) {
        check(!closed) { "compressor closed" }
        digested.getOrPut(version) {
            source.load(version)?.let { bytes -> Digested(ZstdDictCompress(bytes, level), ZstdDictDecompress(bytes)) }
        }
    }

    override fun close() {
        MemoryTrimRegistry.unregister(this)
        val toCloseCompress: List<PooledCompress>
        val toCloseDecompress: List<PooledDecompress>
        val toCloseDicts: List<Digested?>
        synchronized(lock) {
            closed = true
            toCloseCompress = compressPool.toList()
            toCloseDecompress = decompressPool.toList()
            toCloseDicts = digested.values.toList()
            compressPool.clear()
            decompressPool.clear()
            digested.clear()
        }
        toCloseCompress.forEach { it.ctx.close() }
        toCloseDecompress.forEach { it.ctx.close() }
        toCloseDicts.forEach {
            it?.compress?.close()
            it?.decompress?.close()
        }
    }

    private fun prepend(header: Byte, body: ByteArray): ByteArray {
        val out = ByteArray(body.size + 1)
        out[0] = header
        body.copyInto(out, 1)
        return out
    }

    companion object {
        /**
         * libzstd level 12: avoids level 19 (`ZSTD_btultra`) binary-tree optimal parsing RAM/CPU overhead
         * while preserving >= 55% savings on chat bursts alongside pooled native contexts.
         */
        const val DEFAULT_LEVEL = 12
        const val DEFAULT_MAX_DECODED = 4 shl 20
        private const val MAX_POOLED_CONTEXTS = 2
        private const val RETAIN_PAYLOAD_LIMIT = 16 shl 10
        private const val MIN_FRAME_BODY = 5
        private const val ENTROPY_SAMPLE = 1024
        private const val RANDOM_LIKENESS = 0.9

        /**
         * Whether [payload] is (almost) uniformly random, as a transport frame wrapping ciphertext is, so zstd cannot
         * shrink it. Compares the distinct byte values in the first KiB with what random bytes of that length show
         * (`256·(1−(255/256)ⁿ)`); structured or text payloads use markedly fewer. Skipping compression of such frames
         * saves CPU and battery on every send without changing any frame that would have shrunk in practice. Same rule
         * as the Rust gateway's codec.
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
