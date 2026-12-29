package com.aether.core.webrtc.ultralow

import com.aether.core.network.stealth.RoiRequestPayload
import java.nio.ByteBuffer

/** Adaptive capture/encoding budget for Rear/Surroundings micro-video (`4–25 kbps`). */
data class SurroundingsVideoBudget(
    val widthPx: Int,
    val heightPx: Int,
    val targetFps: Float,
    val maxFrameBytes: Int,
    val quality: Int,
)

/**
 * One micro-video frame or Tap-to-Sharpen Region-of-Interest patch sent over `CallMediaKind.SURROUNDINGS_ROI`.
 *
 * Wire header (`8` bytes):
 * - `flags: u8` (`bit0 = IS_ROI_PATCH`, `bit1 = IS_REALITY_SNAPSHOT`)
 * - `x, y, width, height: u8 * 4` (normalized `0..255` overlay rectangle; full frame = `0,0,255,255`)
 * - `codec: u8` (`1 = JPEG`, `2 = WEBP`, `3 = RAW_GRAY`)
 * - `seq: u16`
 * - `imageBytes: [u8]`
 */
data class SurroundingsFrame(
    val isRoiPatch: Boolean,
    val isRealitySnapshot: Boolean,
    val normX: Int,
    val normY: Int,
    val normWidth: Int,
    val normHeight: Int,
    val codecId: Int,
    val seq: Int,
    val imageBytes: ByteArray,
) {
    fun encode(): ByteArray {
        require(imageBytes.size <= MAX_IMAGE_BYTES) { "surroundings image exceeds cap" }
        val flags = (if (isRoiPatch) FLAG_ROI_PATCH else 0) or (if (isRealitySnapshot) FLAG_REALITY_SNAPSHOT else 0)
        val buf = ByteBuffer.allocate(HEADER_LEN + imageBytes.size)
        buf.put(flags.toByte())
        buf.put((normX and 0xFF).toByte())
        buf.put((normY and 0xFF).toByte())
        buf.put((normWidth and 0xFF).toByte())
        buf.put((normHeight and 0xFF).toByte())
        buf.put((codecId and 0xFF).toByte())
        buf.putShort((seq and 0xFFFF).toShort())
        buf.put(imageBytes)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SurroundingsFrame) return false
        return isRoiPatch == other.isRoiPatch &&
            isRealitySnapshot == other.isRealitySnapshot &&
            normX == other.normX &&
            normY == other.normY &&
            normWidth == other.normWidth &&
            normHeight == other.normHeight &&
            codecId == other.codecId &&
            seq == other.seq &&
            imageBytes.contentEquals(other.imageBytes)
    }

    override fun hashCode(): Int {
        var r = isRoiPatch.hashCode()
        r = 31 * r + isRealitySnapshot.hashCode()
        r = 31 * r + normX
        r = 31 * r + normY
        r = 31 * r + normWidth
        r = 31 * r + normHeight
        r = 31 * r + codecId
        r = 31 * r + seq
        r = 31 * r + imageBytes.contentHashCode()
        return r
    }

    companion object {
        const val HEADER_LEN: Int = 8
        const val MAX_IMAGE_BYTES: Int = 12_000
        const val CODEC_JPEG: Int = 1
        const val CODEC_WEBP: Int = 2
        private const val FLAG_ROI_PATCH: Int = 0x01
        private const val FLAG_REALITY_SNAPSHOT: Int = 0x02

        fun decode(raw: ByteArray): SurroundingsFrame {
            require(raw.size >= HEADER_LEN) { "truncated surroundings frame" }
            val buf = ByteBuffer.wrap(raw)
            val flags = buf.get().toInt() and 0xFF
            val x = buf.get().toInt() and 0xFF
            val y = buf.get().toInt() and 0xFF
            val w = buf.get().toInt() and 0xFF
            val h = buf.get().toInt() and 0xFF
            val codec = buf.get().toInt() and 0xFF
            val seq = buf.short.toInt() and 0xFFFF
            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
            return SurroundingsFrame(
                isRoiPatch = (flags and FLAG_ROI_PATCH) != 0,
                isRealitySnapshot = (flags and FLAG_REALITY_SNAPSHOT) != 0,
                normX = x,
                normY = y,
                normWidth = w,
                normHeight = h,
                codecId = codec,
                seq = seq,
                imageBytes = bytes,
            )
        }
    }
}

/**
 * Pure-Kotlin budget & Tap-to-Sharpen ROI planner for Rear/Surroundings micro-video (`4–25 kbps`).
 */
object SurroundingsRoiCodec {
    /** Selects capture resolution, frame rate, and strict per-frame byte budget for [availableVideoBps]. */
    fun budgetFor(availableVideoBps: Long): SurroundingsVideoBudget = when {
        availableVideoBps < 6_000L -> SurroundingsVideoBudget(
            widthPx = 96,
            heightPx = 96,
            targetFps = 0.5f,
            maxFrameBytes = 900,
            quality = 24,
        )
        availableVideoBps < 14_000L -> SurroundingsVideoBudget(
            widthPx = 128,
            heightPx = 128,
            targetFps = 1.0f,
            maxFrameBytes = 1_200,
            quality = 34,
        )
        else -> SurroundingsVideoBudget(
            widthPx = 160,
            heightPx = 160,
            targetFps = 2.0f,
            maxFrameBytes = 1_500,
            quality = 46,
        )
    }

    /** Creates a 6-byte [RoiRequestPayload] centered around a user tap `(tapX, tapY)` in `0f..1f`. */
    fun buildTapToSharpenRequest(
        tapX: Float,
        tapY: Float,
        boxFraction: Float = 0.40f,
        ttlSeconds: Int = 8,
    ): RoiRequestPayload {
        val half = boxFraction.coerceIn(0.15f, 0.80f) / 2f
        val left = (tapX.coerceIn(0f, 1f) - half).coerceIn(0f, 1f - boxFraction)
        val top = (tapY.coerceIn(0f, 1f) - half).coerceIn(0f, 1f - boxFraction)
        return RoiRequestPayload(
            x = (left * 255f).toInt().coerceIn(0, 255),
            y = (top * 255f).toInt().coerceIn(0, 255),
            width = (boxFraction * 255f).toInt().coerceIn(16, 255),
            height = (boxFraction * 255f).toInt().coerceIn(16, 255),
            qualityBoost = 3,
            ttlSeconds = ttlSeconds.coerceIn(1, 30),
        )
    }
}
