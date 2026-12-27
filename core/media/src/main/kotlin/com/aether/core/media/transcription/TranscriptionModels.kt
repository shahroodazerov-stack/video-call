package com.aether.core.media.transcription

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** A downloadable speech model, pinned by SHA-256 of its archive. */
@Immutable
data class TranscriptionModel(
    val id: String,
    val language: String,
    val url: String,
    val sha256Hex: String,
    val archiveBytes: Long,
)

/** Small (~40 MB) Vosk models published by Alpha Cephei; checksums computed from the published archives. */
object VoskModelCatalog {
    private const val BASE = "https://alphacephei.com/vosk/models/"

    val models: ImmutableList<TranscriptionModel> = persistentListOf(
        model("vosk-model-small-en-us-0.15", "en", "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498", 41_205_931),
        model("vosk-model-small-fa-0.42", "fa", "977cb5faa538f3a835ccfd35f5f6d8284b5c450b89c700b9bd4736b66536ad46", 53_431_220),
        model("vosk-model-small-es-0.42", "es", "09b239888f633ef2f0b4e09736e3d9936acfd810bc65d53fad45261762c6511f", 39_817_833),
        model("vosk-model-small-fr-0.22", "fr", "cabf6180e177eb9b3a9a9d43a437bd5e549f3a7d09525e5d69a3fed787be12ad", 42_233_323),
        model("vosk-model-small-de-0.15", "de", "b7e53c90b1f0a38456f4cd62b366ecd58803cd97cd42b06438e2c131713d5e43", 46_499_967),
    )

    fun forLanguage(language: String): TranscriptionModel? = models.firstOrNull { it.language == language }

    private fun model(id: String, language: String, sha: String, bytes: Long) = TranscriptionModel(id, language, "$BASE$id.zip", sha, bytes)
}

/** Install state per model, observed by the "Transcribe" button (download size prompt / progress / ready). */
sealed interface ModelInstallState {
    data object NotInstalled : ModelInstallState

    data class Downloading(val bytes: Long, val total: Long) : ModelInstallState {
        val fraction: Float get() = if (total <= 0) 0f else (bytes.toFloat() / total).coerceIn(0f, 1f)
    }

    data object Installing : ModelInstallState

    data object Installed : ModelInstallState

    data class Failed(val reason: String) : ModelInstallState
}
