package com.aether.core.media.voice

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Supported sub-6 kbps streaming voice codec tiers.
 *
 * Codec2 modes (`450 / 700C / 1300`) are used automatically whenever optional `libcodec2.so` is loaded;
 * otherwise [UltraLowVoiceEngine] transparently runs the built-in pure-Kotlin [Lpc10Vocoder]
 * (`1,280 / 1,600 b/s`) with zero external native dependencies.
 */
enum class VoiceCodecTier(
    val wireId: Int,
    val nominalBps: Int,
    val frameSamples: Int,
    val bytesPerFrame: Int,
    val isCodec2: Boolean,
) {
    CODEC2_450(wireId = 1, nominalBps = 450, frameSamples = 320, bytesPerFrame = 3, isCodec2 = true),
    CODEC2_700C(wireId = 2, nominalBps = 700, frameSamples = 320, bytesPerFrame = 4, isCodec2 = true),
    CODEC2_1300(wireId = 3, nominalBps = 1_300, frameSamples = 320, bytesPerFrame = 7, isCodec2 = true),
    LPC10_1280(wireId = 4, nominalBps = 1_280, frameSamples = 200, bytesPerFrame = 4, isCodec2 = false),
    LPC10_1600(wireId = 5, nominalBps = 1_600, frameSamples = 200, bytesPerFrame = 5, isCodec2 = false),
    ;

    companion object {
        fun fromWireId(id: Int): VoiceCodecTier? = entries.firstOrNull { it.wireId == (id and 0x0F) }
    }
}

/** Optional receiver-side post-filter / on-device neural speech enhancer hook. */
fun interface SpeechPostFilter {
    fun enhance(pcm8k: ShortArray): ShortArray
}

/**
 * Lightweight zero-dependency speech post-filter: gentle DC blocker + soft noise gate + subtle
 * vocal presence boost. Replaced automatically when an optional neural enhancer pack is installed.
 */
class DefaultSpectralPostFilter : SpeechPostFilter {
    private var dcPrevIn = 0.0
    private var dcPrevOut = 0.0
    private var smoothEnv = 0.0

    override fun enhance(pcm8k: ShortArray): ShortArray {
        val out = ShortArray(pcm8k.size)
        for (i in pcm8k.indices) {
            val x = pcm8k[i].toDouble() / 32_768.0
            val hp = x - dcPrevIn + 0.992 * dcPrevOut
            dcPrevIn = x
            dcPrevOut = hp
            smoothEnv = 0.95 * smoothEnv + 0.05 * abs(hp)
            val gate = if (smoothEnv < 0.004) 0.35 else 1.0
            val y = (hp * gate * 1.08).coerceIn(-0.98, 0.98)
            out[i] = (y * 32_767.0).roundToInt().toShort()
        }
        return out
    }
}

/**
 * Result of encoding one `200–400 ms` superframe.
 *
 * @property wireBytes Compact superframe payload (`3`-byte header + active voiced frames only; silent frames cost 0 B).
 * @property allSilent True if every frame in this superframe fell below VAD threshold (caller may skip TX for DTX).
 * @property voicedFrames Number of non-silent frames packed inside [wireBytes].
 * @property activeTier Actual codec tier encoded (may reflect automatic Codec2 -> LPC-10 fallback).
 */
data class EncodedVoiceSuperframe(
    val wireBytes: ByteArray,
    val allSilent: Boolean,
    val voicedFrames: Int,
    val totalFrames: Int,
    val activeTier: VoiceCodecTier,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedVoiceSuperframe) return false
        return wireBytes.contentEquals(other.wireBytes) &&
            allSilent == other.allSilent &&
            voicedFrames == other.voicedFrames &&
            totalFrames == other.totalFrames &&
            activeTier == other.activeTier
    }

    override fun hashCode(): Int {
        var r = wireBytes.contentHashCode()
        r = 31 * r + allSilent.hashCode()
        r = 31 * r + voicedFrames
        r = 31 * r + totalFrames
        r = 31 * r + activeTier.hashCode()
        return r
    }
}

/**
 * Unified streaming sub-6 kbps voice codec engine with `200–400 ms` superframe batching,
 * per-frame DTX silence bitmap (silent frames emit 0 bytes!), automatic Codec2 -> LPC-10 fallback,
 * and pluggable post-filter / neural enhancer.
 *
 * Superframe wire header (`3` bytes):
 * - Byte 0: `(tier.wireId << 4) | (frameCount & 0x0F)` (`frameCount` in `1..15`)
 * - Bytes 1..2: `u16` big-endian `voicedBitmap` (bit `i` = 1 means frame `i` is present in payload;
 *   bit `i` = 0 means frame `i` is DTX silence and decoded as comfort noise).
 */
class UltraLowVoiceEngine(
    requestedTier: VoiceCodecTier = VoiceCodecTier.CODEC2_700C,
    private val codec2Available: () -> Boolean = { LowRateVoice.available },
    private val postFilter: SpeechPostFilter = DefaultSpectralPostFilter(),
    private val enableDtx: Boolean = true,
) : AutoCloseable {
    var activeTier: VoiceCodecTier = resolveTier(requestedTier)
        private set

    private var codec2Enc: LowRateVoice.Stream? = openCodec2IfNeeded(activeTier)
    private var codec2Dec: LowRateVoice.Stream? = openCodec2IfNeeded(activeTier)
    private var lpcEnc = Lpc10Vocoder(lpcModeFor(activeTier))
    private var lpcDec = Lpc10Vocoder(lpcModeFor(activeTier))

    /** Switches voice codec tier cleanly mid-call (e.g. when BitrateLadderFsm changes gears). */
    @Synchronized
    fun setTier(requested: VoiceCodecTier): VoiceCodecTier {
        val resolved = resolveTier(requested)
        if (resolved == activeTier) return activeTier
        codec2Enc?.close()
        codec2Dec?.close()
        activeTier = resolved
        codec2Enc = openCodec2IfNeeded(resolved)
        codec2Dec = openCodec2IfNeeded(resolved)
        lpcEnc = Lpc10Vocoder(lpcModeFor(resolved))
        lpcDec = Lpc10Vocoder(lpcModeFor(resolved))
        return activeTier
    }

    /**
     * Encodes `1..15` contiguous frames (`200–400 ms` typical) of 8 kHz mono PCM into a DTX-masked
     * superframe. Pads trailing partial frame with zeros if needed.
     */
    @Synchronized
    fun encodeSuperframe(pcm8k: ShortArray): EncodedVoiceSuperframe {
        require(pcm8k.isNotEmpty()) { "pcm8k cannot be empty" }
        val tier = activeTier
        val frameSamples = tier.frameSamples
        val totalFrames = ((pcm8k.size + frameSamples - 1) / frameSamples).coerceIn(1, MAX_FRAMES_PER_SUPERFRAME)
        val body = ByteArrayOutputStream(totalFrames * tier.bytesPerFrame)
        var bitmap = 0
        var voicedCount = 0

        for (f in 0 until totalFrames) {
            val start = f * frameSamples
            val frame = ShortArray(frameSamples)
            val copyLen = (pcm8k.size - start).coerceIn(0, frameSamples)
            if (copyLen > 0) pcm8k.copyInto(frame, 0, start, start + copyLen)

            val active = !enableDtx || isFrameActive(frame)
            if (active) {
                bitmap = bitmap or (1 shl f)
                voicedCount++
                val encoded = encodeSingleFrame(tier, frame)
                body.write(encoded)
            }
        }

        val payload = body.toByteArray()
        val out = ByteBuffer.allocate(SUPERFRAME_HEADER_LEN + payload.size)
        out.put(((tier.wireId shl 4) or (totalFrames and 0x0F)).toByte())
        out.putShort((bitmap and 0xFFFF).toShort())
        out.put(payload)
        return EncodedVoiceSuperframe(
            wireBytes = out.array(),
            allSilent = voicedCount == 0,
            voicedFrames = voicedCount,
            totalFrames = totalFrames,
            activeTier = tier,
        )
    }

    /** Decodes a received superframe back into 8 kHz mono PCM and applies [postFilter]. */
    @Synchronized
    fun decodeSuperframe(wireBytes: ByteArray): ShortArray {
        require(wireBytes.size >= SUPERFRAME_HEADER_LEN) { "truncated voice superframe" }
        val header = wireBytes[0].toInt() and 0xFF
        val tier = VoiceCodecTier.fromWireId(header ushr 4)
            ?: throw IllegalArgumentException("unknown voice tier in superframe")
        val totalFrames = header and 0x0F
        require(totalFrames in 1..MAX_FRAMES_PER_SUPERFRAME) { "invalid superframe count: $totalFrames" }
        val bitmap = ((wireBytes[1].toInt() and 0xFF) shl 8) or (wireBytes[2].toInt() and 0xFF)

        val decTier = resolveTier(tier)
        if (decTier != activeTier && !tier.isCodec2) {
            lpcDec = Lpc10Vocoder(lpcModeFor(tier))
        }
        val frameSamples = tier.frameSamples
        val pcmOut = ShortArray(totalFrames * frameSamples)
        var cursor = SUPERFRAME_HEADER_LEN

        for (f in 0 until totalFrames) {
            val active = (bitmap and (1 shl f)) != 0
            val decoded = if (active) {
                require(cursor + tier.bytesPerFrame <= wireBytes.size) { "truncated superframe body" }
                val slice = wireBytes.copyOfRange(cursor, cursor + tier.bytesPerFrame)
                cursor += tier.bytesPerFrame
                decodeSingleFrame(tier, slice)
            } else {
                lpcDec.decodeComfortNoise().copyOf(frameSamples)
            }
            decoded.copyInto(pcmOut, f * frameSamples)
        }
        return postFilter.enhance(pcmOut)
    }

    @Synchronized
    override fun close() {
        codec2Enc?.close()
        codec2Dec?.close()
        codec2Enc = null
        codec2Dec = null
    }

    private fun resolveTier(requested: VoiceCodecTier): VoiceCodecTier {
        if (!requested.isCodec2 || codec2Available()) return requested
        return when (requested) {
            VoiceCodecTier.CODEC2_1300 -> VoiceCodecTier.LPC10_1600
            VoiceCodecTier.CODEC2_700C, VoiceCodecTier.CODEC2_450 -> VoiceCodecTier.LPC10_1280
            else -> requested
        }
    }

    private fun openCodec2IfNeeded(tier: VoiceCodecTier): LowRateVoice.Stream? {
        if (!tier.isCodec2 || !codec2Available()) return null
        val mode = when (tier) {
            VoiceCodecTier.CODEC2_450 -> LowRateVoice.Mode.ULTRA_LOW
            VoiceCodecTier.CODEC2_700C -> LowRateVoice.Mode.LOW
            VoiceCodecTier.CODEC2_1300 -> LowRateVoice.Mode.HIGH
            else -> return null
        }
        return LowRateVoice.openStream(mode)
    }

    private fun encodeSingleFrame(tier: VoiceCodecTier, frame: ShortArray): ByteArray {
        if (tier.isCodec2) {
            val c2 = codec2Enc?.encodeFrames(frame)
            if (c2 != null) return c2
        }
        return lpcEnc.encodeFrame(frame, 0)
    }

    private fun decodeSingleFrame(tier: VoiceCodecTier, bytes: ByteArray): ShortArray {
        if (tier.isCodec2) {
            val c2 = codec2Dec?.decodeFrames(bytes)
            if (c2 != null) return c2
        }
        return if (bytes.size == lpcDec.mode.bytesPerFrame) {
            lpcDec.decodeFrame(bytes, 0)
        } else {
            ShortArray(tier.frameSamples)
        }
    }

    companion object {
        const val SUPERFRAME_HEADER_LEN: Int = 3
        const val MAX_FRAMES_PER_SUPERFRAME: Int = 15

        private fun lpcModeFor(tier: VoiceCodecTier): Lpc10Vocoder.Mode = when (tier) {
            VoiceCodecTier.LPC10_1600, VoiceCodecTier.CODEC2_1300 -> Lpc10Vocoder.Mode.HIGH
            else -> Lpc10Vocoder.Mode.LOW
        }

        private fun isFrameActive(frame: ShortArray): Boolean {
            var sumSq = 0.0
            for (s in frame) {
                val v = s.toDouble() / 32_768.0
                sumSq += v * v
            }
            return kotlin.math.sqrt(sumSq / frame.size) >= Lpc10Vocoder.DEFAULT_VAD_RMS
        }
    }
}
