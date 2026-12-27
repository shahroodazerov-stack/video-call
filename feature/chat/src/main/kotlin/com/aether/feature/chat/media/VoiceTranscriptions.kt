package com.aether.feature.chat.media

import androidx.compose.runtime.Immutable
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.media.transcription.ModelInstallState
import com.aether.core.media.transcription.Transcriber
import com.aether.core.media.transcription.TranscriptionModel
import com.aether.core.media.transcription.TranscriptionModelManager
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a voice note's on-device transcription stands while it is being made (absent once it is stored). */
@Immutable
sealed interface TranscriptionStatus {
    /** The speech model for this language must be downloaded first ([bytes] of it); the user is asked. */
    data class NeedsModel(val bytes: Long) : TranscriptionStatus

    data class Downloading(val fraction: Float) : TranscriptionStatus

    data object Working : TranscriptionStatus

    data object NoSpeech : TranscriptionStatus

    data object Failed : TranscriptionStatus

    /** This device cannot run the speech engine: nothing is downloaded and the action is not offered again. */
    data object Unsupported : TranscriptionStatus
}

/**
 * Phase 129 — transcribes voice notes on the device with the downloadable Vosk models and stores the text on the
 * attachment (it never leaves the device). The model follows the device language, falling back to English; the
 * one-time model download only starts after the user agreed to its size.
 */
class VoiceTranscriptions @Inject constructor(
    private val attachments: AttachmentDao,
    private val models: TranscriptionModelManager,
    private val transcriber: Transcriber,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    private val _states = MutableStateFlow<Map<String, TranscriptionStatus>>(emptyMap())
    val states: StateFlow<Map<String, TranscriptionStatus>> = _states.asStateFlow()

    /** Composer path never installs a model, attaches a file or writes to an incoming message. */
    suspend fun draft(file: File, language: String): String? = withContext(dispatchers.io) {
        try {
            if (transcriber.isReady(language) && transcriber.engineAvailable) {
                transcriber.transcribe(file, language).text.takeIf { it.isNotBlank() }
            } else {
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    private fun model(): TranscriptionModel? = models.modelFor(Locale.getDefault().language) ?: models.modelFor(FALLBACK_LANGUAGE)

    /** Transcribes [attachmentId]; without [allowDownload] a missing model only reports [TranscriptionStatus.NeedsModel]. */
    suspend fun transcribe(attachmentId: String, allowDownload: Boolean) {
        val id = Ulid.parseOrNull(attachmentId) ?: return
        val current = _states.value[attachmentId]
        if (current is TranscriptionStatus.Working || current is TranscriptionStatus.Downloading) return
        val model = usableModel(attachmentId) ?: return
        try {
            if (!withContext(dispatchers.io) { models.isInstalled(model) }) {
                if (!allowDownload) return set(attachmentId, TranscriptionStatus.NeedsModel(model.archiveBytes))
                install(attachmentId, model)
            }
            set(attachmentId, TranscriptionStatus.Working)
            val path = withContext(dispatchers.io) { attachments.get(id)?.localPath }
                ?: return set(attachmentId, TranscriptionStatus.Failed)
            val text = withContext(dispatchers.io) { transcriber.transcribe(File(path), model.language) }.text.trim()
            if (text.isEmpty()) return set(attachmentId, TranscriptionStatus.NoSpeech)
            withContext(dispatchers.io) { attachments.setTranscription(id, text, Instant.ofEpochMilli(clock.nowMillis())) }
            _states.update { it - attachmentId }
        } catch (e: CancellationException) {
            _states.update { it - attachmentId }
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "voice note transcription failed" }
            set(attachmentId, TranscriptionStatus.Failed)
        } catch (e: IllegalStateException) {
            SafeLogger.w(TAG, e) { "voice note transcription unavailable" }
            set(attachmentId, TranscriptionStatus.Failed)
        }
    }

    /** The model to transcribe with, or null once the reason there is none is reported (no model, or no engine). */
    private suspend fun usableModel(attachmentId: String): TranscriptionModel? {
        val model = model()
        val status = when {
            model == null -> TranscriptionStatus.Failed
            !withContext(dispatchers.io) { transcriber.engineAvailable } -> TranscriptionStatus.Unsupported
            else -> return model
        }
        set(attachmentId, status)
        return null
    }

    private suspend fun install(attachmentId: String, model: TranscriptionModel) = coroutineScope {
        set(attachmentId, TranscriptionStatus.Downloading(0f))
        val progress = launch {
            models.states.collect { states ->
                val downloading = states[model.id] as? ModelInstallState.Downloading
                if (downloading != null) set(attachmentId, TranscriptionStatus.Downloading(downloading.fraction))
            }
        }
        try {
            models.install(model)
        } finally {
            progress.cancel()
        }
    }

    private fun set(attachmentId: String, status: TranscriptionStatus) {
        _states.update { it + (attachmentId to status) }
    }

    private companion object {
        const val TAG = "VoiceTranscriptions"
        const val FALLBACK_LANGUAGE = "en"
    }
}
