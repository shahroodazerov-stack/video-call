package com.aether.core.webrtc.ultralow

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import com.aether.core.common.log.SafeLogger
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 100% offline speech synthesis interface for opt-in playback of 320–700 b/s [SemanticSpeechPacket]s.
 * Never performs network requests; falls back gracefully to live captions when no offline voice exists.
 */
interface OfflineSpeechSynthesizer : AutoCloseable {
    fun isLanguageSupported(language: SemanticLanguage): Boolean
    fun speak(packet: SemanticSpeechPacket): Boolean
    fun stop()
}

/** Optional external offline TTS pack hook (e.g. sideloaded / P2P-shared Piper or eSpeak-NG Persian+English pack). */
interface OfflineTtsPackEngine : AutoCloseable {
    fun supports(language: SemanticLanguage): Boolean
    fun synthesizeToPcm(text: String, language: SemanticLanguage, prosody: SpeechProsody): ShortArray?
}

/**
 * Android offline [TextToSpeech] synthesizer with zero network voice usage and automatic fallback to
 * an installed [OfflineTtsPackEngine] when the phone lacks an offline Persian/English system voice.
 */
class AndroidOfflineSpeechSynthesizer(
    context: Context,
    private val packEngine: OfflineTtsPackEngine? = null,
    private val onPackAudio: (ShortArray) -> Unit = {},
) : OfflineSpeechSynthesizer {
    private val ready = AtomicBoolean(false)
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready.set(status == TextToSpeech.SUCCESS)
            if (status != TextToSpeech.SUCCESS) {
                SafeLogger.w(TAG) { "Android offline TTS unavailable (status=$status); captions remain primary" }
            }
        }
    }

    override fun isLanguageSupported(language: SemanticLanguage): Boolean {
        if (packEngine?.supports(language) == true) return true
        val engine = tts ?: return false
        if (!ready.get()) return false
        val avail = engine.isLanguageAvailable(localeFor(language))
        return avail >= TextToSpeech.LANG_AVAILABLE
    }

    override fun speak(packet: SemanticSpeechPacket): Boolean {
        if (packet.text.isBlank()) return false
        if (packEngine?.supports(packet.language) == true) {
            val pcm = packEngine.synthesizeToPcm(packet.text, packet.language, packet.prosody)
            if (pcm != null && pcm.isNotEmpty()) {
                onPackAudio(pcm)
                return true
            }
        }
        val engine = tts ?: return false
        if (!ready.get()) return false
        val locale = localeFor(packet.language)
        if (engine.isLanguageAvailable(locale) < TextToSpeech.LANG_AVAILABLE) return false
        val offlineVoice = runCatching {
            engine.voices?.firstOrNull { v ->
                !v.isNetworkConnectionRequired && v.locale.language.equals(locale.language, ignoreCase = true)
            }
        }.getOrNull()
        if (offlineVoice != null) {
            engine.voice = offlineVoice
        } else {
            engine.language = locale
        }
        engine.setPitch(packet.prosody.pitchMultiplier)
        engine.setSpeechRate(packet.prosody.rateMultiplier)
        val params = Bundle()
        val mode = if (packet.isUrgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return engine.speak(packet.text, mode, params, "aether-sem-${packet.utteranceSeq}") == TextToSpeech.SUCCESS
    }

    override fun stop() {
        runCatching { tts?.stop() }
    }

    override fun close() {
        ready.set(false)
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        runCatching { packEngine?.close() }
    }

    companion object {
        private const val TAG = "OfflineTts"

        fun localeFor(language: SemanticLanguage): Locale = when (language) {
            SemanticLanguage.PERSIAN -> Locale.Builder().setLanguage("fa").setRegion("IR").build()
            SemanticLanguage.ENGLISH -> Locale.US
            SemanticLanguage.ARABIC -> Locale.Builder().setLanguage("ar").build()
            SemanticLanguage.SPANISH -> Locale.Builder().setLanguage("es").build()
            SemanticLanguage.FRENCH -> Locale.FRANCE
        }

        /** Checks whether an offline Piper/eSpeak-NG pack directory has been installed or P2P-received. */
        fun hasOfflinePackInstalled(packsRoot: File, packId: String): Boolean {
            val dir = File(packsRoot, packId)
            return dir.isDirectory && File(dir, "manifest.sha256").isFile
        }
    }
}
