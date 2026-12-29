package com.aether.core.webrtc.ultralow

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Supported offline languages for 320–700 b/s Semantic Speech (Persian `fa` and English `en` first-class). */
enum class SemanticLanguage(val code: Int, val bcp47: String, val isRtl: Boolean) {
    PERSIAN(0, "fa", true),
    ENGLISH(1, "en", false),
    ARABIC(2, "ar", true),
    SPANISH(3, "es", false),
    FRENCH(4, "fr", false),
    ;

    companion object {
        fun fromCode(code: Int): SemanticLanguage = entries.firstOrNull { it.code == (code and 0x07) } ?: ENGLISH

        fun fromBcp47(tag: String): SemanticLanguage =
            entries.firstOrNull { tag.startsWith(it.bcp47, ignoreCase = true) } ?: ENGLISH
    }
}

/** Quantized vocal prosody metadata (`1` byte total) so offline TTS preserves speaker tone & urgency. */
data class SpeechProsody(
    /** `0..15` mapped to pitch multiplier `0.70..1.45` (`8` = neutral 1.0). */
    val pitchLevel: Int = 8,
    /** `0..15` mapped to speaking rate `0.75..1.50` (`8` = neutral 1.0). */
    val rateLevel: Int = 8,
) {
    val pitchMultiplier: Float get() = 0.70f + (pitchLevel.coerceIn(0, 15) / 15f) * 0.75f
    val rateMultiplier: Float get() = 0.75f + (rateLevel.coerceIn(0, 15) / 15f) * 0.75f

    fun packByte(): Int = ((pitchLevel.coerceIn(0, 15) shl 4) or rateLevel.coerceIn(0, 15))

    companion object {
        fun unpackByte(b: Int): SpeechProsody = SpeechProsody(
            pitchLevel = (b ushr 4) and 0x0F,
            rateLevel = b and 0x0F,
        )
    }
}

/**
 * Compact `320–700 bit/s` Semantic Speech frame carrying live incremental ASR text + prosody + language.
 *
 * Typical spoken Persian/English phrases encode to `20–50 bytes` every `1.5–2.5 s` (`~100–250 bit/s`),
 * delivering intelligible live speech + captions + visemes even under hard `320 bit/s` blackouts.
 */
data class SemanticSpeechPacket(
    val utteranceSeq: Int,
    val language: SemanticLanguage,
    val text: String,
    val isFinal: Boolean = true,
    val isQuestion: Boolean = false,
    val isUrgent: Boolean = false,
    val prosody: SpeechProsody = SpeechProsody(),
) {
    fun encode(): ByteArray {
        val utf8 = text.trim().encodeToByteArray()
        require(utf8.size <= MAX_TEXT_BYTES) { "semantic speech text too long" }
        val deflated = deflateRaw(utf8)
        val useDeflate = deflated.size < utf8.size
        val body = if (useDeflate) deflated else utf8
        var flags = (language.code and 0x07) shl 3
        if (isFinal) flags = flags or FLAG_FINAL
        if (isQuestion) flags = flags or FLAG_QUESTION
        if (isUrgent) flags = flags or FLAG_URGENT
        if (useDeflate) flags = flags or FLAG_DEFLATED

        val buf = ByteBuffer.allocate(HEADER_LEN + body.size)
        buf.put(flags.toByte())
        buf.put(prosody.packByte().toByte())
        buf.putShort((utteranceSeq and 0xFFFF).toShort())
        buf.put(body)
        return buf.array()
    }

    companion object {
        const val HEADER_LEN: Int = 4
        const val MAX_TEXT_BYTES: Int = 512
        private const val FLAG_FINAL: Int = 0x01
        private const val FLAG_QUESTION: Int = 0x02
        private const val FLAG_URGENT: Int = 0x04
        private const val FLAG_DEFLATED: Int = 0x40

        fun decode(bytes: ByteArray): SemanticSpeechPacket {
            require(bytes.size >= HEADER_LEN) { "truncated semantic speech packet" }
            val buf = ByteBuffer.wrap(bytes)
            val flags = buf.get().toInt() and 0xFF
            val prosody = SpeechProsody.unpackByte(buf.get().toInt() and 0xFF)
            val seq = buf.short.toInt() and 0xFFFF
            val body = ByteArray(buf.remaining()).also { buf.get(it) }
            val utf8 = if ((flags and FLAG_DEFLATED) != 0) inflateRaw(body) else body
            require(utf8.size <= MAX_TEXT_BYTES) { "decompressed semantic text exceeds limit" }
            return SemanticSpeechPacket(
                utteranceSeq = seq,
                language = SemanticLanguage.fromCode((flags ushr 3) and 0x07),
                text = utf8.decodeToString(),
                isFinal = (flags and FLAG_FINAL) != 0,
                isQuestion = (flags and FLAG_QUESTION) != 0,
                isUrgent = (flags and FLAG_URGENT) != 0,
                prosody = prosody,
            )
        }

        private fun deflateRaw(input: ByteArray): ByteArray {
            if (input.size < 16) return input
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            return try {
                deflater.setInput(input)
                deflater.finish()
                val out = ByteArrayOutputStream(input.size)
                val chunk = ByteArray(128)
                while (!deflater.finished()) {
                    val n = deflater.deflate(chunk)
                    if (n <= 0) break
                    out.write(chunk, 0, n)
                }
                out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        private fun inflateRaw(input: ByteArray): ByteArray {
            val inflater = Inflater(true)
            return try {
                inflater.setInput(input)
                val out = ByteArrayOutputStream(input.size * 2)
                val chunk = ByteArray(128)
                while (!inflater.finished() && out.size() <= MAX_TEXT_BYTES + 1) {
                    val n = inflater.inflate(chunk)
                    if (n <= 0) break
                    out.write(chunk, 0, n)
                }
                out.toByteArray()
            } finally {
                inflater.end()
            }
        }
    }
}

/** Mouth-shape cue generated from Persian or English text so Face-Mesh lip-syncs even at 320 b/s. */
data class VisemeCue(
    val jawOpen: Float,
    val mouthFunnel: Float,
    val mouthSmile: Float,
    val durationMs: Int,
)

/**
 * Pure-Kotlin Persian (`fa`) & English (`en`) grapheme-to-viseme mapper and prosody estimator.
 * Drives realistic Talking-Head lip animation during 320 b/s Semantic Speech with zero extra wire bytes.
 */
object SemanticSpeechEngine {
    /** Converts Persian or English text into timed mouth-shape cues matching [prosody] speaking speed. */
    fun textToVisemes(text: String, prosody: SpeechProsody = SpeechProsody()): List<VisemeCue> {
        val baseMs = (75f / prosody.rateMultiplier).toInt().coerceIn(40, 140)
        val cues = mutableListOf<VisemeCue>()
        for (ch in text) {
            val cue = when (ch.lowercaseChar()) {
                // Closed bilabial / pause
                ' ', ',', '.', '،', '؟', '?', '!' -> VisemeCue(0.0f, 0.0f, 0.05f, baseMs)
                'b', 'p', 'm', 'ب', 'پ', 'م' -> VisemeCue(0.04f, 0.0f, 0.0f, baseMs)
                // Rounded vowels / w / o / u / و
                'o', 'u', 'w', 'و' -> VisemeCue(0.45f, 0.85f, 0.0f, baseMs + 20)
                // Wide open vowels / a / آ / ا / ع / ه
                'a', 'آ', 'ا', 'أ', 'ع', 'ه', 'ح' -> VisemeCue(0.85f, 0.15f, 0.10f, baseMs + 25)
                // Spread smile vowels / i / e / y / ی
                'i', 'e', 'y', 'ی', 'ي' -> VisemeCue(0.35f, 0.0f, 0.65f, baseMs + 15)
                // Labiodental / fricatives
                'f', 'v', 'ف' -> VisemeCue(0.18f, 0.10f, 0.20f, baseMs)
                // Default consonant
                else -> VisemeCue(0.28f, 0.12f, 0.12f, baseMs)
            }
            cues += cue
        }
        if (cues.isNotEmpty()) cues += VisemeCue(0.0f, 0.0f, 0.05f, baseMs)
        return cues
    }

    /** Estimates [SpeechProsody] from raw 8 kHz mono PCM energy & zero-crossing cadence. */
    fun estimateProsody(pcm8k: ShortArray): SpeechProsody {
        if (pcm8k.isEmpty()) return SpeechProsody()
        var sumSq = 0.0
        var zcr = 0
        for (i in pcm8k.indices) {
            val v = pcm8k[i].toDouble() / 32_768.0
            sumSq += v * v
            if (i > 0 && ((pcm8k[i] >= 0) != (pcm8k[i - 1] >= 0))) zcr++
        }
        val rms = kotlin.math.sqrt(sumSq / pcm8k.size)
        val zcrRatio = zcr.toDouble() / pcm8k.size.toDouble()
        val pitchLevel = (4 + (zcrRatio * 40.0).toInt()).coerceIn(2, 14)
        val rateLevel = (6 + (rms * 30.0).toInt()).coerceIn(4, 14)
        return SpeechProsody(pitchLevel = pitchLevel, rateLevel = rateLevel)
    }

    /** Detects whether text is predominantly Persian/Arabic script vs Latin so RTL & TTS locale match. */
    fun detectLanguage(text: String, fallback: SemanticLanguage = SemanticLanguage.PERSIAN): SemanticLanguage {
        var persianCount = 0
        var latinCount = 0
        for (ch in text) {
            when (ch.code) {
                in 0x0600..0x06FF -> persianCount++
                in 'A'.code..'Z'.code, in 'a'.code..'z'.code -> latinCount++
            }
        }
        return when {
            persianCount > latinCount -> SemanticLanguage.PERSIAN
            latinCount > persianCount -> SemanticLanguage.ENGLISH
            else -> fallback
        }
    }
}
