package com.aether.core.media.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin 8 kHz mono Linear Predictive Coding (LPC-10) parametric speech vocoder.
 *
 * Provides guaranteed out-of-the-box sub-2 kbps voice calling (`1,280 b/s` LOW or `1,600 b/s` HIGH)
 * with zero external native or LGPL dependencies whenever optional `libcodec2.so` is not bundled.
 *
 * Frame geometry:
 * - `200` samples = `25 ms` at `8,000 Hz` (`40 frames/s`).
 * - [Mode.LOW]: `4 bytes/frame` (`1,280 bit/s`) — 6 quantized reflection coefficients, pitch/voicing, log-gain.
 * - [Mode.HIGH]: `5 bytes/frame` (`1,600 bit/s`) — 8 quantized reflection coefficients, pitch/voicing, log-gain.
 * - Reflection coefficients `k_i` stay strictly in `(-0.96, 0.96)` and synthesis uses a lattice
 *   all-pole filter, guaranteeing unconditional BIBO stability across arbitrary or corrupted inputs.
 */
class Lpc10Vocoder(val mode: Mode = Mode.HIGH) {
    enum class Mode(val code: Int, val order: Int, val bytesPerFrame: Int, val nominalBps: Int) {
        LOW(code = 1, order = 6, bytesPerFrame = 4, nominalBps = 1_280),
        HIGH(code = 2, order = 8, bytesPerFrame = 5, nominalBps = 1_600),
    }

    // Encoder state
    private var encPreEmphasisPrev: Double = 0.0

    // Decoder state (phase-continuous across frames for natural vocal pitch)
    private val latticeState = DoubleArray(MAX_ORDER + 1)
    private var decDeEmphasisPrev: Double = 0.0
    private var pitchPhase: Double = 0.0
    private var prngState: Int = 0x1357_9BDF

    fun reset() {
        encPreEmphasisPrev = 0.0
        latticeState.fill(0.0)
        decDeEmphasisPrev = 0.0
        pitchPhase = 0.0
        prngState = 0x1357_9BDF
    }

    /** Returns true when a `200`-sample frame contains speech energy above the DTX silence floor. */
    fun isSpeechActive(pcm: ShortArray, offset: Int = 0, thresholdRms: Double = DEFAULT_VAD_RMS): Boolean {
        if (offset + FRAME_SAMPLES > pcm.size) return false
        var sumSq = 0.0
        for (i in 0 until FRAME_SAMPLES) {
            val s = pcm[offset + i].toDouble() / 32_768.0
            sumSq += s * s
        }
        return sqrt(sumSq / FRAME_SAMPLES) >= thresholdRms
    }

    /** Encodes one 25 ms (`200`-sample) 8 kHz mono frame into `4` (LOW) or `5` (HIGH) bytes. */
    fun encodeFrame(pcm: ShortArray, offset: Int = 0): ByteArray {
        require(offset >= 0 && offset + FRAME_SAMPLES <= pcm.size) { "need at least $FRAME_SAMPLES PCM samples" }
        val pre = DoubleArray(FRAME_SAMPLES)
        var prev = encPreEmphasisPrev
        var rawEnergy = 0.0
        var zcr = 0
        for (i in 0 until FRAME_SAMPLES) {
            val x = pcm[offset + i].toDouble() / 32_768.0
            rawEnergy += x * x
            if (i > 0 && ((pcm[offset + i] >= 0) != (pcm[offset + i - 1] >= 0))) zcr++
            pre[i] = x - PRE_EMPHASIS * prev
            prev = x
        }
        encPreEmphasisPrev = prev

        // Apply Hamming window for autocorrelation analysis.
        val win = DoubleArray(FRAME_SAMPLES) { i -> pre[i] * HAMMING[i] }

        // Compute autocorrelation lags 0..order for Levinson-Durbin.
        val order = mode.order
        val r = DoubleArray(order + 1)
        for (lag in 0..order) {
            var acc = 0.0
            for (i in lag until FRAME_SAMPLES) acc += win[i] * win[i - lag]
            r[lag] = acc
        }

        // Levinson-Durbin recursion producing strictly bounded reflection coefficients k[1..order].
        val k = DoubleArray(order)
        val a = DoubleArray(order + 1)
        val aPrev = DoubleArray(order + 1)
        var err = r[0] + 1e-9
        for (m in 1..order) {
            var sum = r[m]
            for (j in 1 until m) sum += aPrev[j] * r[m - j]
            val km = (-sum / err).coerceIn(-MAX_REFLECTION, MAX_REFLECTION)
            k[m - 1] = km
            a[m] = km
            for (j in 1 until m) a[j] = aPrev[j] + km * aPrev[m - j]
            err *= (1.0 - km * km).coerceAtLeast(1e-6)
            for (j in 1..m) aPrev[j] = a[j]
        }

        // Residual RMS gain & pitch estimation over 55..400 Hz (lags 20..145).
        val gainRms = sqrt((err / FRAME_SAMPLES).coerceAtLeast(1e-10))
        val pitchLag = estimatePitchLag(pre, rawEnergy, zcr)

        return packParameters(gainRms, pitchLag, k)
    }

    /** Decodes one `4`- or `5`-byte frame back into `200` samples of 8 kHz mono 16-bit PCM. */
    fun decodeFrame(encoded: ByteArray, offset: Int = 0): ShortArray {
        require(offset >= 0 && offset + mode.bytesPerFrame <= encoded.size) {
            "need at least ${mode.bytesPerFrame} encoded bytes"
        }
        val params = unpackParameters(encoded, offset)
        val out = ShortArray(FRAME_SAMPLES)
        val order = mode.order
        val pitchPeriod = params.pitchLag.toDouble()
        val voiced = params.pitchLag > 0
        val gain = params.gainRms

        for (n in 0 until FRAME_SAMPLES) {
            val exc = if (voiced) {
                pitchPhase += 1.0
                if (pitchPhase >= pitchPeriod) {
                    pitchPhase -= pitchPeriod
                    // Pulse scaled by sqrt(period) so voiced energy matches residual RMS.
                    gain * sqrt(pitchPeriod) * 0.85
                } else {
                    // Subtle glottal aspiration keeps vowel timbre natural.
                    gain * nextUnitNoise() * 0.08
                }
            } else {
                gain * nextUnitNoise() * 0.9
            }

            // All-pole lattice synthesis filter (unconditionally stable for |k_i| < 1).
            var f = exc
            for (m in order downTo 1) {
                val km = params.reflections[m - 1]
                f -= km * latticeState[m - 1]
                latticeState[m] = latticeState[m - 1] + km * f
            }
            latticeState[0] = f

            // De-emphasis + soft limiter.
            val y = f + PRE_EMPHASIS * decDeEmphasisPrev
            decDeEmphasisPrev = y
            val clamped = softClip(y)
            out[n] = (clamped * 32_767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /** Generates subtle comfort-noise silence for DTX gaps while keeping filter state clean. */
    fun decodeComfortNoise(): ShortArray {
        val out = ShortArray(FRAME_SAMPLES)
        for (i in 0 until FRAME_SAMPLES) {
            decDeEmphasisPrev *= 0.9
            val sample = (nextUnitNoise() * 0.0012 * 32_767.0).roundToInt()
            out[i] = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun estimatePitchLag(pre: DoubleArray, rawEnergy: Double, zcr: Int): Int {
        if (rawEnergy < 1e-6 || zcr > 110) return 0
        var r0 = 1e-9
        for (i in 0 until FRAME_SAMPLES) r0 += pre[i] * pre[i]
        var bestLag = 0
        var bestCorr = 0.0
        for (lag in MIN_PITCH_LAG..MAX_PITCH_LAG) {
            var acc = 0.0
            for (i in lag until FRAME_SAMPLES) acc += pre[i] * pre[i - lag]
            val norm = acc / r0
            if (norm > bestCorr) {
                bestCorr = norm
                bestLag = lag
            }
        }
        return if (bestCorr >= VOICING_CORR_THRESHOLD) bestLag else 0
    }

    private fun packParameters(gainRms: Double, pitchLag: Int, k: DoubleArray): ByteArray {
        val bits = BitWriter(mode.bytesPerFrame)
        if (mode == Mode.LOW) {
            bits.write(quantizeGain(gainRms, 5), 5)
            bits.write(quantizePitch(pitchLag, 6), 6)
            // 21 bits across 6 reflection coefficients: 4+4+4+3+3+3 = 21 -> total 32 bits (4 bytes).
            val widths = intArrayOf(4, 4, 4, 3, 3, 3)
            for (i in 0 until 6) bits.write(quantizeReflection(k[i], widths[i]), widths[i])
        } else {
            bits.write(quantizeGain(gainRms, 6), 6)
            bits.write(quantizePitch(pitchLag, 7), 7)
            // 27 bits across 8 reflection coefficients: 4+4+4+3+3+3+3+3 = 27 -> total 40 bits (5 bytes).
            val widths = intArrayOf(4, 4, 4, 3, 3, 3, 3, 3)
            for (i in 0 until 8) bits.write(quantizeReflection(k[i], widths[i]), widths[i])
        }
        return bits.toByteArray()
    }

    private fun unpackParameters(encoded: ByteArray, offset: Int): DecodedParams {
        val bits = BitReader(encoded, offset)
        val gain: Double
        val pitch: Int
        val k = DoubleArray(mode.order)
        if (mode == Mode.LOW) {
            gain = dequantizeGain(bits.read(5), 5)
            pitch = dequantizePitch(bits.read(6), 6)
            val widths = intArrayOf(4, 4, 4, 3, 3, 3)
            for (i in 0 until 6) k[i] = dequantizeReflection(bits.read(widths[i]), widths[i])
        } else {
            gain = dequantizeGain(bits.read(6), 6)
            pitch = dequantizePitch(bits.read(7), 7)
            val widths = intArrayOf(4, 4, 4, 3, 3, 3, 3, 3)
            for (i in 0 until 8) k[i] = dequantizeReflection(bits.read(widths[i]), widths[i])
        }
        return DecodedParams(gain, pitch, k)
    }

    private fun nextUnitNoise(): Double {
        var x = prngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        prngState = if (x == 0) 0x5A5A_3C3C else x
        return (prngState.toDouble() / Int.MAX_VALUE.toDouble()).coerceIn(-1.0, 1.0)
    }

    private data class DecodedParams(val gainRms: Double, val pitchLag: Int, val reflections: DoubleArray)

    private class BitWriter(byteLen: Int) {
        private val out = ByteArray(byteLen)
        private var bitPos = 0

        fun write(value: Int, width: Int) {
            for (i in (width - 1) downTo 0) {
                val bit = (value ushr i) and 1
                val byteIdx = bitPos ushr 3
                val shift = 7 - (bitPos and 7)
                if (bit != 0) out[byteIdx] = (out[byteIdx].toInt() or (1 shl shift)).toByte()
                bitPos++
            }
        }

        fun toByteArray(): ByteArray = out
    }

    private class BitReader(private val data: ByteArray, private val baseOffset: Int) {
        private var bitPos = 0

        fun read(width: Int): Int {
            var v = 0
            for (i in 0 until width) {
                val byteIdx = baseOffset + (bitPos ushr 3)
                val shift = 7 - (bitPos and 7)
                val bit = (data[byteIdx].toInt() ushr shift) and 1
                v = (v shl 1) or bit
                bitPos++
            }
            return v
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 8_000
        const val FRAME_SAMPLES: Int = 200
        const val FRAME_DURATION_MS: Int = 25
        const val DEFAULT_VAD_RMS: Double = 0.008
        private const val MAX_ORDER: Int = 8
        private const val PRE_EMPHASIS: Double = 0.9375
        private const val MAX_REFLECTION: Double = 0.95
        private const val MIN_PITCH_LAG: Int = 20
        private const val MAX_PITCH_LAG: Int = 145
        private const val VOICING_CORR_THRESHOLD: Double = 0.30
        private const val MIN_LOG_GAIN: Double = -8.0
        private const val MAX_LOG_GAIN: Double = 0.0

        private val HAMMING = DoubleArray(FRAME_SAMPLES) { i ->
            0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_SAMPLES - 1))
        }

        private fun quantizeGain(gainRms: Double, bits: Int): Int {
            val levels = (1 shl bits) - 1
            val lg = ln(gainRms.coerceAtLeast(1e-5)).coerceIn(MIN_LOG_GAIN, MAX_LOG_GAIN)
            val norm = (lg - MIN_LOG_GAIN) / (MAX_LOG_GAIN - MIN_LOG_GAIN)
            return (norm * levels).roundToInt().coerceIn(0, levels)
        }

        private fun dequantizeGain(code: Int, bits: Int): Double {
            val levels = (1 shl bits) - 1
            if (code <= 0) return 0.0
            val norm = code.toDouble() / levels.toDouble()
            return exp(MIN_LOG_GAIN + norm * (MAX_LOG_GAIN - MIN_LOG_GAIN))
        }

        private fun quantizePitch(lag: Int, bits: Int): Int {
            if (lag <= 0) return 0
            val levels = (1 shl bits) - 1
            val norm = (lag - MIN_PITCH_LAG).toDouble() / (MAX_PITCH_LAG - MIN_PITCH_LAG).toDouble()
            return 1 + (norm.coerceIn(0.0, 1.0) * (levels - 1)).roundToInt()
        }

        private fun dequantizePitch(code: Int, bits: Int): Int {
            if (code <= 0) return 0
            val levels = (1 shl bits) - 1
            val norm = (code - 1).toDouble() / max(1, levels - 1).toDouble()
            return (MIN_PITCH_LAG + norm * (MAX_PITCH_LAG - MIN_PITCH_LAG)).roundToInt()
        }

        /** Log-area-ratio style nonlinear compression concentrates resolution near |k| -> 1. */
        private fun quantizeReflection(k: Double, bits: Int): Int {
            val levels = (1 shl bits) - 1
            val clamped = k.coerceIn(-MAX_REFLECTION, MAX_REFLECTION)
            val lar = 0.5 * ln((1.0 + clamped) / (1.0 - clamped))
            val norm = ((lar / 1.9) * 0.5 + 0.5).coerceIn(0.0, 1.0)
            return (norm * levels).roundToInt().coerceIn(0, levels)
        }

        private fun dequantizeReflection(code: Int, bits: Int): Double {
            val levels = (1 shl bits) - 1
            val norm = code.toDouble() / levels.toDouble()
            val lar = (norm * 2.0 - 1.0) * 1.9
            val e2 = exp(2.0 * lar)
            return ((e2 - 1.0) / (e2 + 1.0)).coerceIn(-MAX_REFLECTION, MAX_REFLECTION)
        }

        private fun softClip(x: Double): Double {
            val a = min(max(x, -2.5), 2.5)
            return a / (1.0 + 0.25 * a * a)
        }
    }
}
