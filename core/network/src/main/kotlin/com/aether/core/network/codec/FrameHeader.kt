package com.aether.core.network.codec

/**
 * One-byte payload header shared bit-for-bit with the Go relay (`backend/internal/codec`), master spec §4.1:
 *
 * `header = (codec shl 4) or dictionaryVersion`
 *  - codec [CODEC_RAW]: the payload follows verbatim; the version nibble is 0.
 *  - codec [CODEC_ZSTD_DICT]: a magicless zstd frame (no dictionary id, no checksum, content size present)
 *    compressed with the static dictionary named by the version nibble ([DICT_CHAT_V1] = `chat_v1.zdict`).
 *
 * Only payloads larger than [MIN_COMPRESS_SIZE] bytes are compressed, and only when that makes them smaller.
 */
object FrameHeader {
    const val CODEC_RAW = 0x0
    const val CODEC_ZSTD_DICT = 0x1
    const val CODEC_COMPACT = 0x2
    const val DICT_CHAT_V1 = 1
    const val HEADER_COMPACT_V1: Byte = (CODEC_COMPACT shl 4).toByte()
    const val MIN_COMPRESS_SIZE = 48
    const val MAX_DICT_VERSION = 0xF

    fun of(codec: Int, dictionaryVersion: Int): Byte {
        require(codec in 0..MAX_DICT_VERSION && dictionaryVersion in 0..MAX_DICT_VERSION)
        return ((codec shl 4) or dictionaryVersion).toByte()
    }

    fun codec(header: Byte): Int = (header.toInt() and 0xF0) ushr 4

    fun dictionaryVersion(header: Byte): Int = header.toInt() and 0x0F
}
