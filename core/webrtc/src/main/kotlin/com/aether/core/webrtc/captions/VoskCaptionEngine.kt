package com.aether.core.webrtc.captions

import com.aether.core.common.log.SafeLogger
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.vosk.Model
import org.vosk.Recognizer

/** Vosk (Kaldi) offline recognizer over a model installed by [VoskModelStore]. Feed from one worker thread. */
class VoskCaptionEngine(private val modelDir: File) : CaptionEngine {
    override val kind = CaptionEngineKind.VOSK
    private val _segments = MutableSharedFlow<CaptionSegment>(extraBufferCapacity = BUFFER)
    override val segments: Flow<CaptionSegment> = _segments.asSharedFlow()
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var lastPartial = ""

    override suspend fun start(): Boolean = try {
        val m = Model(modelDir.absolutePath)
        model = m
        recognizer = Recognizer(m, CaptionEngine.SAMPLE_RATE.toFloat())
        true
    } catch (e: IOException) {
        SafeLogger.e(TAG, e) { "vosk model failed to load" }
        stop()
        false
    } catch (e: LinkageError) {
        // The native engine does not load here (no matching ABI, or 16 KB pages: its libraries are 4 KB aligned).
        SafeLogger.w(TAG, e) { "speech engine unavailable on this device" }
        stop()
        false
    }

    override fun feed(pcm: ShortArray, length: Int) {
        val r = recognizer ?: return
        if (r.acceptWaveForm(pcm, length)) {
            VoskJson.field(r.result, "text")?.let { emit(CaptionSegment(it, final = true)) }
            lastPartial = ""
        } else {
            val partial = VoskJson.field(r.partialResult, "partial") ?: return
            if (partial != lastPartial) {
                lastPartial = partial
                emit(CaptionSegment(partial, final = false))
            }
        }
    }

    override fun stop() {
        recognizer?.let { r -> VoskJson.field(r.finalResult, "text")?.let { emit(CaptionSegment(it, final = true)) } }
        recognizer?.close()
        model?.close()
        recognizer = null
        model = null
    }

    private fun emit(segment: CaptionSegment) {
        _segments.tryEmit(segment)
    }

    private companion object {
        const val TAG = "VoskCaptions"
        const val BUFFER = 32
    }
}

/** Minimal reader for Vosk's flat result JSON (`{"partial" : "..."}` / `{"text" : "..."}`). */
object VoskJson {
    fun field(json: String?, key: String): String? {
        if (json == null) return null
        val match = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json) ?: return null
        return unescape(match.groupValues[1]).takeIf { it.isNotBlank() }
    }

    private fun unescape(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                when (n) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'u' -> if (i + UNICODE_LEN < s.length) {
                        out.append(s.substring(i + 2, i + UNICODE_LEN + 1).toInt(HEX).toChar())
                        i += UNICODE_LEN - 1
                    }
                    else -> out.append(n)
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private const val HEX = 16
    private const val UNICODE_LEN = 5
}
