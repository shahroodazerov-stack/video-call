package com.aether.core.webrtc.ultralow

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Compact 6-DOF head pose + 16 core ARKit-compatible facial expression blendshapes (`0..1`).
 *
 * Encodes to **20 bytes** as a full keyframe or **6–18 bytes** as a delta frame:
 * - `10 fps` ≈ `1.2–1.6 kbps` (talking-head video call!)
 * - `2 fps` ≈ `320–450 bit/s` (extreme blackout visual ticks!)
 */
data class FaceMotionFrame(
    val timestampMs: Long = 0L,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val tx: Float = 0f,
    val ty: Float = 0f,
    val tz: Float = 0f,
    val eyeBlinkLeft: Float = 0f,
    val eyeBlinkRight: Float = 0f,
    val eyeLookX: Float = 0.5f,
    val eyeLookY: Float = 0.5f,
    val jawOpen: Float = 0f,
    val mouthFunnel: Float = 0f,
    val mouthPucker: Float = 0f,
    val mouthSmileLeft: Float = 0f,
    val mouthSmileRight: Float = 0f,
    val mouthFrown: Float = 0f,
    val mouthStretch: Float = 0f,
    val browInnerUp: Float = 0f,
    val browOuterUpLeft: Float = 0f,
    val browOuterUpRight: Float = 0f,
    val browDown: Float = 0f,
    val cheekPuff: Float = 0f,
) {
    fun toBlendshapeArray(): FloatArray = floatArrayOf(
        eyeBlinkLeft, eyeBlinkRight, eyeLookX, eyeLookY,
        jawOpen, mouthFunnel, mouthPucker, mouthSmileLeft,
        mouthSmileRight, mouthFrown, mouthStretch, browInnerUp,
        browOuterUpLeft, browOuterUpRight, browDown, cheekPuff,
    )

    fun toPoseArray(): FloatArray = floatArrayOf(yawDeg, pitchDeg, rollDeg, tx, ty, tz)

    companion object {
        const val BLENDSHAPE_COUNT: Int = 16
        const val KEYFRAME_BYTES: Int = 20
        val NEUTRAL = FaceMotionFrame()

        fun fromArrays(timestampMs: Long, pose: FloatArray, blendshapes: FloatArray): FaceMotionFrame {
            require(pose.size == 6 && blendshapes.size == BLENDSHAPE_COUNT)
            return FaceMotionFrame(
                timestampMs = timestampMs,
                yawDeg = pose[0],
                pitchDeg = pose[1],
                rollDeg = pose[2],
                tx = pose[3],
                ty = pose[4],
                tz = pose[5],
                eyeBlinkLeft = blendshapes[0],
                eyeBlinkRight = blendshapes[1],
                eyeLookX = blendshapes[2],
                eyeLookY = blendshapes[3],
                jawOpen = blendshapes[4],
                mouthFunnel = blendshapes[5],
                mouthPucker = blendshapes[6],
                mouthSmileLeft = blendshapes[7],
                mouthSmileRight = blendshapes[8],
                mouthFrown = blendshapes[9],
                mouthStretch = blendshapes[10],
                browInnerUp = blendshapes[11],
                browOuterUpLeft = blendshapes[12],
                browOuterUpRight = blendshapes[13],
                browDown = blendshapes[14],
                cheekPuff = blendshapes[15],
            )
        }
    }
}

/**
 * Stateful keyframe + sparse-delta codec for [FaceMotionFrame] vectors.
 * Guarantees a full keyframe is at most `20` bytes and typical delta updates are `5–14` bytes.
 */
class FaceMeshCodec {
    private var lastEncodedPose: IntArray? = null
    private var lastEncodedShapes: IntArray? = null
    private var lastDecodedPose = IntArray(6) { 128 }
    private var lastDecodedShapes = IntArray(FaceMotionFrame.BLENDSHAPE_COUNT) { i -> if (i == 2 || i == 3) 32 else 0 }

    fun reset() {
        lastEncodedPose = null
        lastEncodedShapes = null
        lastDecodedPose = IntArray(6) { 128 }
        lastDecodedShapes = IntArray(FaceMotionFrame.BLENDSHAPE_COUNT) { i -> if (i == 2 || i == 3) 32 else 0 }
    }

    fun encode(frame: FaceMotionFrame, forceKeyframe: Boolean = false): ByteArray {
        val qPose = quantizePose(frame)
        val qShapes = quantizeShapes(frame)
        val prevPose = lastEncodedPose
        val prevShapes = lastEncodedShapes

        val shouldKeyframe = forceKeyframe || prevPose == null || prevShapes == null
        val encoded = if (shouldKeyframe) {
            encodeKeyframe(qPose, qShapes)
        } else {
            val delta = encodeDelta(qPose, qShapes, prevPose, prevShapes)
            if (delta.size < FaceMotionFrame.KEYFRAME_BYTES) delta else encodeKeyframe(qPose, qShapes)
        }
        lastEncodedPose = qPose
        lastEncodedShapes = qShapes
        return encoded
    }

    fun decode(bytes: ByteArray, timestampMs: Long = 0L): FaceMotionFrame {
        require(bytes.isNotEmpty()) { "empty face motion frame" }
        val hdr = bytes[0].toInt() and 0xFF
        val version = hdr ushr 4
        require(version == VERSION) { "unsupported face motion version: $version" }
        val isKeyframe = (hdr and FLAG_KEYFRAME) != 0

        if (isKeyframe) {
            require(bytes.size == FaceMotionFrame.KEYFRAME_BYTES) { "invalid face keyframe length: ${bytes.size}" }
            for (i in 0 until 6) lastDecodedPose[i] = bytes[1 + i].toInt() and 0xFF
            unpack6BitShapes(bytes, 7, lastDecodedShapes)
        } else {
            require(bytes.size >= 4) { "truncated face delta header" }
            val mask = ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
            var cursor = 4
            for (i in 0 until 6) {
                if ((mask and (1 shl i)) != 0) {
                    require(cursor < bytes.size) { "truncated face delta pose" }
                    lastDecodedPose[i] = bytes[cursor++].toInt() and 0xFF
                }
            }
            for (i in 0 until FaceMotionFrame.BLENDSHAPE_COUNT) {
                if ((mask and (1 shl (6 + i))) != 0) {
                    require(cursor < bytes.size) { "truncated face delta shape" }
                    lastDecodedShapes[i] = bytes[cursor++].toInt() and 0x3F
                }
            }
        }
        return dequantize(timestampMs, lastDecodedPose, lastDecodedShapes)
    }

    private fun encodeKeyframe(qPose: IntArray, qShapes: IntArray): ByteArray {
        val out = ByteArray(FaceMotionFrame.KEYFRAME_BYTES)
        out[0] = ((VERSION shl 4) or FLAG_KEYFRAME).toByte()
        for (i in 0 until 6) out[1 + i] = qPose[i].toByte()
        pack6BitShapes(qShapes, out, 7)
        // Byte 19: reserved checksum/parity byte for quick corruption checks.
        var xor = 0
        for (i in 0 until 19) xor = xor xor (out[i].toInt() and 0xFF)
        out[19] = xor.toByte()
        return out
    }

    private fun encodeDelta(qPose: IntArray, qShapes: IntArray, prevPose: IntArray, prevShapes: IntArray): ByteArray {
        var mask = 0
        val changed = ByteBuffer.allocate(26)
        for (i in 0 until 6) {
            if (abs(qPose[i] - prevPose[i]) >= POSE_DELTA_EPS) {
                mask = mask or (1 shl i)
                changed.put(qPose[i].toByte())
            }
        }
        for (i in 0 until FaceMotionFrame.BLENDSHAPE_COUNT) {
            if (abs(qShapes[i] - prevShapes[i]) >= SHAPE_DELTA_EPS) {
                mask = mask or (1 shl (6 + i))
                changed.put(qShapes[i].toByte())
            }
        }
        val payloadLen = changed.position()
        val out = ByteArray(4 + payloadLen)
        out[0] = (VERSION shl 4).toByte()
        out[1] = ((mask ushr 16) and 0xFF).toByte()
        out[2] = ((mask ushr 8) and 0xFF).toByte()
        out[3] = (mask and 0xFF).toByte()
        changed.array().copyInto(out, 4, 0, payloadLen)
        return out
    }

    companion object {
        private const val VERSION: Int = 1
        private const val FLAG_KEYFRAME: Int = 0x01
        private const val POSE_DELTA_EPS: Int = 2
        private const val SHAPE_DELTA_EPS: Int = 2

        private fun quantizePose(f: FaceMotionFrame): IntArray = intArrayOf(
            quantSigned(f.yawDeg / 60f),
            quantSigned(f.pitchDeg / 45f),
            quantSigned(f.rollDeg / 45f),
            quantSigned(f.tx),
            quantSigned(f.ty),
            quantSigned(f.tz),
        )

        private fun quantizeShapes(f: FaceMotionFrame): IntArray {
            val arr = f.toBlendshapeArray()
            return IntArray(arr.size) { i -> (arr[i].coerceIn(0f, 1f) * 63f).roundToInt().coerceIn(0, 63) }
        }

        private fun dequantize(ts: Long, qPose: IntArray, qShapes: IntArray): FaceMotionFrame {
            val pose = floatArrayOf(
                dequantSigned(qPose[0]) * 60f,
                dequantSigned(qPose[1]) * 45f,
                dequantSigned(qPose[2]) * 45f,
                dequantSigned(qPose[3]),
                dequantSigned(qPose[4]),
                dequantSigned(qPose[5]),
            )
            val shapes = FloatArray(qShapes.size) { i -> (qShapes[i].coerceIn(0, 63) / 63f) }
            return FaceMotionFrame.fromArrays(ts, pose, shapes)
        }

        private fun quantSigned(norm: Float): Int = ((norm.coerceIn(-1f, 1f) * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)

        private fun dequantSigned(q: Int): Float = ((q.coerceIn(0, 255) / 255f) * 2f - 1f)

        // Packs 16 6-bit values (96 bits = 12 bytes) into out[offset..offset+11].
        private fun pack6BitShapes(shapes: IntArray, out: ByteArray, offset: Int) {
            for (g in 0 until 4) {
                val base = g * 4
                val v0 = shapes[base] and 0x3F
                val v1 = shapes[base + 1] and 0x3F
                val v2 = shapes[base + 2] and 0x3F
                val v3 = shapes[base + 3] and 0x3F
                val word = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
                out[offset + g * 3] = ((word ushr 16) and 0xFF).toByte()
                out[offset + g * 3 + 1] = ((word ushr 8) and 0xFF).toByte()
                out[offset + g * 3 + 2] = (word and 0xFF).toByte()
            }
        }

        private fun unpack6BitShapes(src: ByteArray, offset: Int, dst: IntArray) {
            for (g in 0 until 4) {
                val word = ((src[offset + g * 3].toInt() and 0xFF) shl 16) or
                    ((src[offset + g * 3 + 1].toInt() and 0xFF) shl 8) or
                    (src[offset + g * 3 + 2].toInt() and 0xFF)
                val base = g * 4
                dst[base] = (word ushr 18) and 0x3F
                dst[base + 1] = (word ushr 12) and 0x3F
                dst[base + 2] = (word ushr 6) and 0x3F
                dst[base + 3] = word and 0x3F
            }
        }
    }
}

/** Normalized Camera2 hardware face-detection rectangle (`0..1`) requiring zero Google Play Services. */
data class HardwareFaceBox(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
)

/** Pluggable zero-GMS face motion extractor (standalone MediaPipe/TFLite pack OR built-in audio+Camera2 fallback). */
interface FaceMotionExtractor {
    fun extract(timestampMs: Long, pcm8k: ShortArray?, faceBox: HardwareFaceBox?): FaceMotionFrame
}

/**
 * Built-in zero-ML Play-Services-free fallback extractor:
 * combines real-time voice envelope/zero-crossing formants (driving lip opening & rounding),
 * Android Camera2 hardware face-box coordinates (driving smooth 6-DOF head pan/tilt/zoom),
 * and natural spontaneous blinking (`~15 blinks/min`).
 */
class AudioAndFaceBoxMotionExtractor : FaceMotionExtractor {
    private var smoothJaw = 0f
    private var smoothFunnel = 0f
    private var smoothYaw = 0f
    private var smoothPitch = 0f

    override fun extract(timestampMs: Long, pcm8k: ShortArray?, faceBox: HardwareFaceBox?): FaceMotionFrame {
        var rms = 0f
        var zcr = 0f
        if (pcm8k != null && pcm8k.isNotEmpty()) {
            var sumSq = 0.0
            var crossings = 0
            for (i in pcm8k.indices) {
                val s = pcm8k[i].toDouble() / 32_768.0
                sumSq += s * s
                if (i > 0 && ((pcm8k[i] >= 0) != (pcm8k[i - 1] >= 0))) crossings++
            }
            rms = sqrt(sumSq / pcm8k.size).toFloat()
            zcr = crossings.toFloat() / pcm8k.size.toFloat()
        }
        val targetJaw = ((rms - 0.01f) * 5.2f).coerceIn(0f, 0.92f)
        val targetFunnel = if (targetJaw > 0.1f) ((0.22f - zcr) * 3.0f).coerceIn(0f, 0.75f) else 0f
        smoothJaw = 0.55f * smoothJaw + 0.45f * targetJaw
        smoothFunnel = 0.6f * smoothFunnel + 0.4f * targetFunnel

        // Natural blink pulse every ~3.8 seconds lasting ~160 ms.
        val blinkPhaseMs = (timestampMs % 3_800L).toInt()
        val blink = if (blinkPhaseMs < 160) sin((blinkPhaseMs / 160.0) * PI).toFloat() else 0f

        val tx = faceBox?.let { (it.centerX - 0.5f) * 2f }?.coerceIn(-1f, 1f) ?: 0f
        val ty = faceBox?.let { (it.centerY - 0.5f) * 2f }?.coerceIn(-1f, 1f) ?: 0f
        val tz = faceBox?.let { ((it.width - 0.35f) * 2.5f).coerceIn(-1f, 1f) } ?: 0f
        smoothYaw = 0.75f * smoothYaw + 0.25f * (tx * 18f)
        smoothPitch = 0.75f * smoothPitch + 0.25f * (-ty * 14f)

        return FaceMotionFrame(
            timestampMs = timestampMs,
            yawDeg = smoothYaw,
            pitchDeg = smoothPitch,
            rollDeg = smoothYaw * 0.15f,
            tx = tx * 0.3f,
            ty = ty * 0.3f,
            tz = tz * 0.3f,
            eyeBlinkLeft = blink,
            eyeBlinkRight = blink,
            eyeLookX = (0.5f + tx * 0.15f).coerceIn(0f, 1f),
            eyeLookY = (0.5f + ty * 0.15f).coerceIn(0f, 1f),
            jawOpen = smoothJaw,
            mouthFunnel = smoothFunnel,
            mouthSmileLeft = 0.12f + smoothJaw * 0.15f,
            mouthSmileRight = 0.12f + smoothJaw * 0.15f,
            browInnerUp = (smoothJaw * 0.28f).coerceIn(0f, 0.4f),
        )
    }
}
