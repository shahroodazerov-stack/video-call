package com.aether.core.media.voice

import android.media.MediaPlayer
import androidx.compose.runtime.Immutable
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import java.io.IOException
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Everything the recorder UI renders. */
@Immutable
data class VoiceRecorderUiState(
    val phase: VoiceRecordingPhase = VoiceRecordingPhase.Idle,
    val elapsedMs: Long = 0,
    val amplitudes: ImmutableList<Float> = persistentListOf(),
    /** Pre-send review: the finished note's waveform and playback state. */
    val reviewWaveform: ImmutableList<Float> = persistentListOf(),
    val reviewDurationMs: Long = 0,
    val isPreviewPlaying: Boolean = false,
    val previewProgress: Float = 0f,
    val bitrate: Int = 0,
    val error: Boolean = false,
)

/**
 * Glue between gestures ([VoiceRecordingStateMachine]), the [VoiceNoteRecorder] engine and pre-send review playback.
 * Create one per composer (`attach(scope)` with the screen's scope); [onSend] receives the finished note.
 */
class VoiceNoteRecorderController @Inject constructor(
    private val recorder: VoiceNoteRecorder,
    private val dispatchers: AetherDispatchers,
) {
    private lateinit var scope: CoroutineScope
    private lateinit var machine: VoiceRecordingStateMachine
    private var onSend: (RecordedVoiceNote) -> Unit = {}
    private var review: RecordedVoiceNote? = null
    private var player: MediaPlayer? = null
    private var mirror: Job? = null
    private var progressJob: Job? = null

    private val _state = MutableStateFlow(VoiceRecorderUiState())
    val state: StateFlow<VoiceRecorderUiState> = _state.asStateFlow()

    fun attach(
        scope: CoroutineScope,
        lockDistancePx: Float,
        cancelDistancePx: Float,
        rtl: Boolean,
        onSend: (RecordedVoiceNote) -> Unit,
    ) {
        this.scope = scope
        this.onSend = onSend
        machine = VoiceRecordingStateMachine(lockDistancePx, cancelDistancePx, rtl = rtl)
    }

    fun dispatch(event: VoiceRecordingEvent) {
        val effect = machine.on(event, recorder.elapsedMs.value)
        when (effect) {
            VoiceRecordingEffect.START -> start()
            VoiceRecordingEffect.PAUSE -> recorder.pause()
            VoiceRecordingEffect.RESUME -> recorder.resume()
            VoiceRecordingEffect.STOP_FOR_REVIEW -> stopForReview()
            VoiceRecordingEffect.SEND -> send()
            VoiceRecordingEffect.DISCARD -> discard()
            VoiceRecordingEffect.LOCKED, null -> Unit
        }
        _state.update { it.copy(phase = machine.phase) }
    }

    /** Read-only access while reviewing. Ownership stays with the recorder until send or discard. */
    fun reviewedNote(): RecordedVoiceNote? = review

    fun togglePreview() {
        val note = review ?: return
        val p = player ?: MediaPlayer().also { mp ->
            try {
                mp.setDataSource(note.file.absolutePath)
                mp.prepare()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "preview unavailable" }
                mp.release()
                return
            }
            mp.setOnCompletionListener { _state.update { s -> s.copy(isPreviewPlaying = false, previewProgress = 0f) } }
            player = mp
        }
        if (p.isPlaying) p.pause() else p.start()
        _state.update { it.copy(isPreviewPlaying = p.isPlaying) }
        progressJob?.cancel()
        if (p.isPlaying) {
            progressJob = scope.launch(dispatchers.main) {
                while (p.isPlaying) {
                    _state.update { it.copy(previewProgress = p.currentPosition.toFloat() / p.duration.coerceAtLeast(1)) }
                    delay(PROGRESS_MS)
                }
            }
        }
    }

    fun seekPreview(fraction: Float) {
        val p = player ?: return
        p.seekTo((fraction.coerceIn(0f, 1f) * p.duration).toInt())
        _state.update { it.copy(previewProgress = fraction) }
    }

    /** Releases the microphone and player (call from `DisposableEffect.onDispose`). */
    fun release() {
        // Discard through the state machine: the controller outlives the composer, so a phase left behind here would
        // leave the next composer showing a recording that no button can end.
        if (::machine.isInitialized) dispatch(VoiceRecordingEvent.Cancel)
    }

    private fun start() {
        try {
            recorder.start(scope)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "could not start recording" }
            machine.on(VoiceRecordingEvent.Cancel)
            _state.value = VoiceRecorderUiState(error = true)
            return
        }
        mirror?.cancel()
        mirror = scope.launch(dispatchers.main) {
            recorder.amplitudes.collect { a -> _state.update { it.copy(amplitudes = a, elapsedMs = recorder.elapsedMs.value) } }
        }
        _state.update { it.copy(error = false) }
    }

    private fun stopForReview() {
        mirror?.cancel()
        val note = recorder.stop()
        if (note == null) {
            machine.on(VoiceRecordingEvent.Cancel)
            _state.value = VoiceRecorderUiState()
            return
        }
        review = note
        _state.update {
            it.copy(
                reviewWaveform = WaveformBuilder.fromBytes(note.waveform).toImmutableList(),
                reviewDurationMs = note.durationMs,
                bitrate = note.config.bitrate,
            )
        }
    }

    private fun send() {
        mirror?.cancel()
        releasePlayer()
        val note = review ?: recorder.stop()
        review = null
        _state.value = VoiceRecorderUiState()
        if (note != null) onSend(note)
    }

    private fun discard() {
        mirror?.cancel()
        releasePlayer()
        review?.file?.delete()
        review = null
        if (recorder.isRecording) recorder.cancel()
        _state.value = VoiceRecorderUiState()
    }

    private fun releasePlayer() {
        progressJob?.cancel()
        player?.release()
        player = null
    }

    private companion object {
        const val TAG = "VoiceController"
        const val PROGRESS_MS = 50L
    }
}
