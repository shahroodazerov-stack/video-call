package com.aether.core.media.transcription

import androidx.compose.runtime.Immutable
import java.io.File
import java.util.Locale

/** Final transcript of one voice note. Never leaves the device. */
@Immutable
data class Transcript(val text: String, val language: String, val audioDurationMs: Long) {
    val isEmpty: Boolean get() = text.isBlank()
}

/**
 * Private, offline speech-to-text. Implementations must not upload audio anywhere; models are downloaded once
 * (checksum-pinned) and run locally.
 */
interface Transcriber {
    /** Languages (BCP-47 primary tags) a model exists for. */
    val supportedLanguages: Set<String>

    /** Whether the model for [language] is already installed (no download needed). */
    fun isReady(language: String): Boolean

    /**
     * Whether this device can run the speech engine at all. When it cannot, no model should be offered for download.
     * May load the native engine: call it off the main thread.
     */
    val engineAvailable: Boolean get() = true

    /**
     * Transcribes a decrypted local audio file. [onPartial] receives the running hypothesis for live display.
     * Throws [TranscriptionUnavailableException] when the model is missing.
     */
    suspend fun transcribe(audio: File, language: String, onPartial: (String) -> Unit = {}): Transcript

    /** Picks the best supported language for the user's locale, or null if none. */
    fun languageFor(locale: Locale): String? = locale.language.takeIf { it in supportedLanguages }
}

class TranscriptionUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
