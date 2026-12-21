package com.aether.core.media.circle

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.MainThread
import androidx.camera.core.CameraSelector
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.ExperimentalPersistentRecording
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.aether.core.common.log.SafeLogger
import com.aether.core.media.storage.MediaWorkspace
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Live capture telemetry for the circle overlay. */
data class VideoCircleCaptureState(
    val frontCamera: Boolean = true,
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val elapsedMs: Long = 0,
    val canFlip: Boolean = false,
)

/**
 * CameraX engine for round video notes: Preview + VideoCapture with a 1:1 [ViewPort] so preview and recording share
 * the same square crop, front camera mirrored. Recordings are *persistent*, so [flip] rebinds the other camera
 * without ending the file. The intermediate SD recording is re-encoded to 360×360 H.264 ~350 kbps / AAC 16 kbps by
 * [VideoCircleController]. All methods are main-thread (CameraX binding is lifecycle/main bound).
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalPersistentRecording::class])
class VideoCircleRecorder(private val context: Context, private val workspace: MediaWorkspace) {
    private var provider: ProcessCameraProvider? = null
    private var owner: LifecycleOwner? = null
    private var preview: Preview? = null
    private var capture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var output: File? = null
    private var finalized: CompletableDeferred<File?>? = null

    private val _state = MutableStateFlow(VideoCircleCaptureState())
    val state: StateFlow<VideoCircleCaptureState> = _state.asStateFlow()

    /**
     * Binds camera preview to [surfaceProvider] (a square PreviewView) for [lifecycleOwner]; throws
     * [NoCameraException] on camera-less devices.
     */
    @MainThread
    suspend fun bind(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider) {
        val cameraProvider = provider ?: ProcessCameraProvider.awaitInstance(context).also { provider = it }
        owner = lifecycleOwner
        val previewUseCase = Preview.Builder().build().also { it.surfaceProvider = surfaceProvider }
        preview = previewUseCase
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.SD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
            .setTargetVideoEncodingBitRate(VideoCircleSpec.CAPTURE_BITRATE)
            .build()
        capture = VideoCapture.Builder(recorder).setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY).build()
        val front = cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
        val back = cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
        if (!front && !back) throw NoCameraException()
        _state.update { it.copy(frontCamera = front, canFlip = front && back) }
        rebind()
    }

    /** Starts a persistent recording into a scratch file. Audio is included when the mic permission is granted. */
    @MainThread
    @SuppressLint("MissingPermission")
    @androidx.annotation.OptIn(ExperimentalPersistentRecording::class)
    fun start() {
        val videoCapture = checkNotNull(capture) { "bind() first" }
        if (recording != null) return
        val file = workspace.newScratchFile("mp4")
        output = file
        finalized = CompletableDeferred()
        var pending = videoCapture.output.prepareRecording(context, FileOutputOptions.Builder(file).build()).asPersistentRecording()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(context), ::onEvent)
        _state.update { it.copy(isRecording = true, isPaused = false, elapsedMs = 0) }
    }

    /** Switches front/back camera; an active recording continues into the same file. */
    @MainThread
    fun flip() {
        if (!_state.value.canFlip) return
        _state.update { it.copy(frontCamera = !it.frontCamera) }
        rebind()
    }

    @MainThread
    fun pause() {
        recording?.pause()
        _state.update { it.copy(isPaused = true) }
    }

    @MainThread
    fun resume() {
        recording?.resume()
        _state.update { it.copy(isPaused = false) }
    }

    /** Stops and waits for the muxer to finalize; returns the raw file or null on error/too short. */
    @MainThread
    suspend fun stop(): File? {
        val done = finalized ?: return null
        recording?.stop()
        recording = null
        return done.await()
    }

    /** Stops and deletes the recording. */
    @MainThread
    fun cancel() {
        recording?.close()
        recording = null
        output?.delete()
        output = null
        _state.update { it.copy(isRecording = false, isPaused = false, elapsedMs = 0) }
    }

    /** Unbinds the camera (call when the overlay leaves composition). */
    @MainThread
    fun unbind() {
        cancel()
        provider?.unbindAll()
        owner = null
    }

    private fun rebind() {
        val cameraProvider = provider ?: return
        val lifecycleOwner = owner ?: return
        val group = UseCaseGroup.Builder()
            .setViewPort(ViewPort.Builder(SQUARE, checkNotNull(preview).targetRotation).build())
            .addUseCase(checkNotNull(preview))
            .addUseCase(checkNotNull(capture))
            .build()
        val selector = if (_state.value.frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(lifecycleOwner, selector, group)
    }

    private fun onEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Status -> {
                val ms = TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos)
                _state.update { it.copy(elapsedMs = ms) }
                if (ms >= VideoCircleSpec.MAX_DURATION_MS) recording?.stop()
            }
            is VideoRecordEvent.Finalize -> {
                val file = output
                val ok = !event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                if (!ok) SafeLogger.w(TAG, event.cause) { "circle recording failed: ${event.error}" }
                _state.update { it.copy(isRecording = false, isPaused = false) }
                recording = null
                val usable = ok && file != null && file.length() > 0
                if (!usable) file?.delete()
                finalized?.complete(if (usable) file else null)
                finalized = null
            }
            else -> Unit
        }
    }

    private companion object {
        const val TAG = "CircleRecorder"
        val SQUARE = android.util.Rational(1, 1)
    }

    /** Thrown when no usable camera exists. */
    class NoCameraException : IOException("no camera available")
}
