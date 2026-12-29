package com.aether.core.media.transcription

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/**
 * [Transcriber] backed by Vosk (Kaldi) small models. Audio is decoded with the platform codec, resampled to 16 kHz
 * mono and streamed into the recognizer on the default dispatcher; nothing leaves the device. The loaded [Model] is
 * cached for the last language used (~70 MB RAM), released automatically on [onTrimMemory] or [release].
 */
@Singleton
class VoskTranscriber @Inject constructor(
    private val models: TranscriptionModelManager,
    private val dispatchers: AetherDispatchers,
) : Transcriber, MemoryTrimmable {
    private var loaded: Pair<String, Model>? = null

    init {
        MemoryTrimRegistry.register(this)
    }

    override val supportedLanguages: Set<String> get() = models.models.mapTo(mutableSetOf()) { it.language }

    override fun isReady(language: String): Boolean = models.modelFor(language)?.let(models::isInstalled) == true

    /** Loads the native engine once; a device that cannot (ABI, 16 KB pages) never gets a model offered. */
    override val engineAvailable: Boolean by lazy {
        try {
            speechEngine { LibVosk.setLogLevel(LogLevel.WARNINGS) }
            true
        } catch (e: TranscriptionUnavailableException) {
            SafeLogger.w(TAG, e) { "speech engine unavailable on this device" }
            false
        }
    }

    override suspend fun transcribe(audio: File, language: String, onPartial: (String) -> Unit): Transcript {
        val descriptor = models.modelFor(language) ?: throw TranscriptionUnavailableException("no model for language")
        if (!models.isInstalled(descriptor)) throw TranscriptionUnavailableException("model not installed")
        return withContext(dispatchers.default) {
            val model = modelFor(language, models.modelRoot(descriptor))
            val segments = StringBuilder()
            val durationMs = Recognizer(model, PcmResampler.SPEECH_RATE.toFloat()).use { recognizer ->
                val decoded = AudioPcmDecoder().decode(audio) { pcm ->
                    if (recognizer.acceptWaveForm(pcm, pcm.size)) {
                        segments.appendSegment(textOf(recognizer.result, "text"))
                    } else {
                        onPartial(joinPartial(segments, textOf(recognizer.partialResult, "partial")))
                    }
                }
                segments.appendSegment(textOf(recognizer.finalResult, "text"))
                decoded
            }
            Transcript(segments.toString(), language, durationMs)
        }
    }

    /** Frees the native model memory (call on trim-memory or when the user disables transcription). */
    @Synchronized
    fun release() {
        loaded?.second?.close()
        loaded = null
    }

    override fun onTrimMemory(level: MemoryTrimLevel) {
        release()
    }

    @Synchronized
    private fun modelFor(language: String, root: File): Model {
        loaded?.let { (lang, model) -> if (lang == language) return model }
        release()
        SafeLogger.i(TAG) { "loading speech model for $language" }
        return speechEngine {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            Model(root.absolutePath)
        }.also { loaded = language to it }
    }

    internal companion object {
        private const val TAG = "VoskTranscriber"

        /**
         * Runs [block], which loads the native speech engine. A device that cannot load it (no matching ABI, or a
         * 16 KB-page device: the engine's libraries are 4 KB aligned) gets "unavailable" instead of a crash; JNA
         * reports that as an [UnsatisfiedLinkError] the first time and a [NoClassDefFoundError] after.
         */
        inline fun <T> speechEngine(block: () -> T): T = try {
            block()
        } catch (e: LinkageError) {
            throw TranscriptionUnavailableException("speech engine unavailable on this device", e)
        }

        fun textOf(json: String, key: String): String = runCatching { JSONObject(json).optString(key) }.getOrDefault("").trim()

        fun joinPartial(done: CharSequence, partial: String): String = when {
            done.isEmpty() -> partial
            partial.isEmpty() -> done.toString()
            else -> "$done $partial"
        }

        private fun StringBuilder.appendSegment(text: String) {
            if (text.isEmpty()) return
            if (isNotEmpty()) append(' ')
            append(text)
        }
    }
}
