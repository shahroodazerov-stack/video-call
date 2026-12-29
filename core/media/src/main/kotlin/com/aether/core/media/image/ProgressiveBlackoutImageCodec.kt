package com.aether.core.media.image

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Layer index in Aether's 3-layer Sub-2 KB Progressive Blackout Photo pipeline. */
enum class ProgressivePhotoLayer(val code: Int, val maxBudgetBytes: Int) {
    /** Immediate ~25 B ThumbHash placeholder. */
    LAYER0_THUMBHASH(0, 48),

    /** Ultra-compact recognizable preview (~400–800 B; arrives in ~15 s at 320 b/s). */
    LAYER1_TINY_PREVIEW(1, 900),

    /** Sharp full blackout photo (`2–4 KB` AVIF/WebP/JPEG). */
    LAYER2_SHARP_PHOTO(2, 4_096),

    /** 1-bit adaptive-threshold Document / Receipt Scan (`< 1.5 KB` crisp readable Persian/English text!). */
    DOCUMENT_SCAN_1BIT(3, 2_048),
    ;

    companion object {
        fun fromCode(code: Int): ProgressivePhotoLayer? = entries.firstOrNull { it.code == (code and 0xFF) }
    }
}

/** One progressive image layer packet ready to travel over stealth compact/media transport. */
data class ProgressiveImagePacket(
    val imageId: ByteArray,
    val layer: ProgressivePhotoLayer,
    val width: Int,
    val height: Int,
    val payload: ByteArray,
) {
    fun encode(): ByteArray {
        require(imageId.size == 16) { "imageId must be 16 bytes" }
        require(payload.size <= layer.maxBudgetBytes) { "payload ${payload.size} exceeds ${layer.maxBudgetBytes} B budget" }
        val buf = ByteBuffer.allocate(HEADER_LEN + payload.size)
        buf.put(VERSION.toByte())
        buf.put(layer.code.toByte())
        buf.put(imageId)
        buf.putShort(width.toShort())
        buf.putShort(height.toShort())
        buf.put(payload)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProgressiveImagePacket) return false
        return imageId.contentEquals(other.imageId) &&
            layer == other.layer &&
            width == other.width &&
            height == other.height &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = imageId.contentHashCode()
        r = 31 * r + layer.hashCode()
        r = 31 * r + width
        r = 31 * r + height
        r = 31 * r + payload.contentHashCode()
        return r
    }

    companion object {
        const val VERSION: Int = 1
        const val HEADER_LEN: Int = 22

        fun decode(raw: ByteArray): ProgressiveImagePacket {
            require(raw.size >= HEADER_LEN) { "truncated progressive image packet" }
            val buf = ByteBuffer.wrap(raw)
            val version = buf.get().toInt() and 0xFF
            require(version == VERSION) { "unsupported progressive image version $version" }
            val layer = ProgressivePhotoLayer.fromCode(buf.get().toInt() and 0xFF)
                ?: throw IllegalArgumentException("unknown progressive layer")
            val id = ByteArray(16).also { buf.get(it) }
            val width = buf.short.toInt() and 0xFFFF
            val height = buf.short.toInt() and 0xFFFF
            val payload = ByteArray(buf.remaining()).also { buf.get(it) }
            require(payload.size <= layer.maxBudgetBytes) { "layer payload exceeds budget" }
            return ProgressiveImagePacket(id, layer, width, height, payload)
        }
    }
}

/**
 * Pure-Kotlin **1-Bit Adaptive-Threshold Document Scan Codec** (`~400–1,000 bytes` per full page of
 * crisp readable Persian or English text, receipts, or IDs!).
 *
 * Pipeline:
 * 1. Local-mean integral-image adaptive binarization (removes uneven phone camera shadows!).
 * 2. 1-bit horizontal bit-packing (`8` pixels/byte).
 * 3. Row-to-row XOR predictive filtering (vertical strokes & whitespace collapse to dense zeros).
 * 4. Raw Deflate (`BEST_COMPRESSION`).
 */
object DocumentScanCodec {
    private const val MAGIC_0: Byte = 0x41 // 'A'
    private const val MAGIC_1: Byte = 0x44 // 'D' (Aether Doc)

    /**
     * Binarizes grayscale [luma] (`0..255`, length `width * height`) via integral-image local adaptive
     * thresholding and compresses to a compact 1-bit document scan byte stream.
     */
    fun encodeGrayscaleDocument(
        luma: ByteArray,
        width: Int,
        height: Int,
        windowRadius: Int = 12,
        bias: Int = 14,
    ): ByteArray {
        require(width in 16..1024 && height in 16..1400) { "document dimensions out of bounds" }
        require(luma.size == width * height) { "luma size mismatch" }

        // Build 2D summed-area table (integral image) for O(1) shadow-invariant local mean.
        val stride = width + 1
        val integral = IntArray(stride * (height + 1))
        for (y in 0 until height) {
            var rowSum = 0
            val srcOff = y * width
            val dstOff = (y + 1) * stride
            val prevOff = y * stride
            for (x in 0 until width) {
                rowSum += luma[srcOff + x].toInt() and 0xFF
                integral[dstOff + x + 1] = integral[prevOff + x + 1] + rowSum
            }
        }

        val rowBytes = (width + 7) / 8
        val packed = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val y0 = (y - windowRadius).coerceAtLeast(0)
            val y1 = (y + windowRadius + 1).coerceAtMost(height)
            val rowOut = y * rowBytes
            for (x in 0 until width) {
                val x0 = (x - windowRadius).coerceAtLeast(0)
                val x1 = (x + windowRadius + 1).coerceAtMost(width)
                val area = (x1 - x0) * (y1 - y0)
                val sum = integral[y1 * stride + x1] -
                    integral[y0 * stride + x1] -
                    integral[y1 * stride + x0] +
                    integral[y0 * stride + x0]
                val localMean = sum / area
                val pixel = luma[y * width + x].toInt() and 0xFF
                // Dark ink (below local mean - bias) -> bit 1; paper background -> bit 0.
                if (pixel < localMean - bias) {
                    val bIdx = rowOut + (x ushr 3)
                    packed[bIdx] = (packed[bIdx].toInt() or (1 shl (7 - (x and 7)))).toByte()
                }
            }
        }

        // Row-XOR predictive filter makes contiguous strokes and whitespace highly compressible.
        val filtered = ByteArray(packed.size)
        for (y in 0 until height) {
            val rowOff = y * rowBytes
            if (y == 0) {
                packed.copyInto(filtered, 0, 0, rowBytes)
            } else {
                val prevOff = (y - 1) * rowBytes
                for (b in 0 until rowBytes) {
                    filtered[rowOff + b] = (packed[rowOff + b].toInt() xor packed[prevOff + b].toInt()).toByte()
                }
            }
        }

        val compressed = deflateRaw(filtered)
        val out = ByteBuffer.allocate(6 + compressed.size)
        out.put(MAGIC_0)
        out.put(MAGIC_1)
        out.putShort(width.toShort())
        out.putShort(height.toShort())
        out.put(compressed)
        return out.array()
    }

    /** Decodes a 1-bit document scan back into grayscale bytes (`0` = black ink, `255` = white paper). */
    fun decodeToGrayscale(encoded: ByteArray): DecodedDocumentScan {
        require(encoded.size >= 7 && encoded[0] == MAGIC_0 && encoded[1] == MAGIC_1) { "invalid document scan header" }
        val buf = ByteBuffer.wrap(encoded, 2, encoded.size - 2)
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        require(width in 16..1024 && height in 16..1400) { "invalid document scan dimensions" }
        val rowBytes = (width + 7) / 8
        val expectedPacked = rowBytes * height
        val comp = ByteArray(buf.remaining()).also { buf.get(it) }
        val filtered = inflateRaw(comp, expectedPacked)
        require(filtered.size == expectedPacked) { "corrupt document scan length" }

        val packed = ByteArray(expectedPacked)
        for (y in 0 until height) {
            val rowOff = y * rowBytes
            if (y == 0) {
                filtered.copyInto(packed, 0, 0, rowBytes)
            } else {
                val prevOff = (y - 1) * rowBytes
                for (b in 0 until rowBytes) {
                    packed[rowOff + b] = (filtered[rowOff + b].toInt() xor packed[prevOff + b].toInt()).toByte()
                }
            }
        }

        val luma = ByteArray(width * height)
        for (y in 0 until height) {
            val rowOff = y * rowBytes
            val dstRow = y * width
            for (x in 0 until width) {
                val bit = (packed[rowOff + (x ushr 3)].toInt() ushr (7 - (x and 7))) and 1
                luma[dstRow + x] = if (bit == 1) 0.toByte() else 0xFF.toByte()
            }
        }
        return DecodedDocumentScan(width = width, height = height, luma = luma)
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size / 4)
            val tmp = ByteArray(512)
            while (!deflater.finished()) {
                val n = deflater.deflate(tmp)
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateRaw(input: ByteArray, maxBytes: Int): ByteArray {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(maxBytes)
            val tmp = ByteArray(512)
            while (!inflater.finished() && out.size() <= maxBytes) {
                val n = inflater.inflate(tmp)
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}

data class DecodedDocumentScan(val width: Int, val height: Int, val luma: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedDocumentScan) return false
        return width == other.width && height == other.height && luma.contentEquals(other.luma)
    }

    override fun hashCode(): Int {
        var r = width
        r = 31 * r + height
        r = 31 * r + luma.contentHashCode()
        return r
    }
}
