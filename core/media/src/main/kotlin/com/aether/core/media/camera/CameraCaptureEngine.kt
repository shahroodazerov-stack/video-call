package com.aether.core.media.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.annotation.MainThread
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.aether.core.common.log.SafeLogger
import com.aether.core.media.storage.MediaWorkspace
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine

/** Vendor capture modes exposed via CameraX Extensions. */
enum class CaptureMode(val extensionMode: Int) {
    AUTO(ExtensionMode.NONE),
    NIGHT(ExtensionMode.NIGHT),
    HDR(ExtensionMode.HDR),
}

/** The flash button's states. For video, [ON] keeps the lamp lit while recording. */
enum class FlashMode(internal val imageCapture: Int) {
    OFF(ImageCapture.FLASH_MODE_OFF),
    AUTO(ImageCapture.FLASH_MODE_AUTO),
    ON(ImageCapture.FLASH_MODE_ON),
    ;

    fun next(): FlashMode = entries[(ordinal + 1) % entries.size]
}

/** What the camera screen renders. */
@Immutable
data class CameraUiState(
    val front: Boolean = false,
    val canFlip: Boolean = false,
    val mode: CaptureMode = CaptureMode.AUTO,
    val availableModes: ImmutableSet<CaptureMode> = persistentSetOf(CaptureMode.AUTO),
    val zoomRatio: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val exposureIndex: Int = 0,
    val exposureMin: Int = 0,
    val exposureMax: Int = 0,
    val exposureStepNum: Int = 0,
    val exposureStepDen: Int = 1,
    val videoAvailable: Boolean = true,
    val hasFlash: Boolean = false,
    val flash: FlashMode = FlashMode.OFF,
    val isRecording: Boolean = false,
    val recordedMs: Long = 0,
    val isCapturing: Boolean = false,
    val bound: Boolean = false,
    val error: Boolean = false,
)

/**
 * CameraX engine for the in-app camera (Phase 131): Preview + ImageCapture + VideoCapture, tap-to-focus/meter,
 * exposure compensation, pinch zoom, and Night/HDR vendor extensions where the device offers them (extension modes
 * bind without video when the vendor implementation cannot combine them). Captures land in scratch storage and are
 * deleted by the caller after sending. Main-thread only.
 */
class CameraCaptureEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val workspace: MediaWorkspace,
) {
    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var owner: LifecycleOwner? = null
    private var preview: Preview? = null
    private var camera: Camera? = null
    private val imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
    private val videoCapture = VideoCapture.withOutput(
        Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.FHD)).build(),
    )
    private var recording: Recording? = null
    private var videoFile: File? = null
    private var videoDone: CompletableDeferred<CapturedShot?>? = null

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    @MainThread
    suspend fun bind(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider) {
        val p = provider ?: ProcessCameraProvider.awaitInstance(context).also { provider = it }
        val ext = extensions ?: runCatching { ExtensionsManager.getInstanceAsync(context, p).await(context) }
            .onFailure { SafeLogger.w(TAG, it) { "extensions unavailable" } }
            .getOrNull()
            .also { extensions = it }
        owner = lifecycleOwner
        preview = Preview.Builder().build().also { it.surfaceProvider = surfaceProvider }
        val hasBack = p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
        val hasFront = p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
        if (!hasBack && !hasFront) {
            _state.update { it.copy(error = true) }
            return
        }
        _state.update { it.copy(front = !hasBack, canFlip = hasBack && hasFront) }
        rebind()
        SafeLogger.d(TAG) { "camera bound (extensions=${ext != null})" }
    }

    @MainThread
    fun flip() {
        if (!_state.value.canFlip || _state.value.isRecording) return
        _state.update { it.copy(front = !it.front, mode = CaptureMode.AUTO) }
        rebind()
    }

    @MainThread
    fun setMode(mode: CaptureMode) {
        if (mode !in _state.value.availableModes || _state.value.isRecording) return
        _state.update { it.copy(mode = mode) }
        rebind()
    }

    @MainThread
    fun cycleFlash() {
        if (!_state.value.hasFlash || _state.value.isRecording) return
        _state.update { it.copy(flash = it.flash.next()) }
        imageCapture.flashMode = _state.value.flash.imageCapture
    }

    /** Focuses and meters at [point] (from `PreviewView.meteringPointFactory`), auto-cancelling after 3 s. */
    @MainThread
    fun focus(point: MeteringPoint) {
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(FOCUS_RESET_S, TimeUnit.SECONDS)
            .build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    /** Slider in [-1, 1] → exposure compensation index. */
    @MainThread
    fun setExposure(slider: Float) {
        val s = _state.value
        val index = CameraMath.exposureIndex(slider, s.exposureMin, s.exposureMax)
        camera?.cameraControl?.setExposureCompensationIndex(index)
        _state.update { it.copy(exposureIndex = index) }
    }

    @MainThread
    fun pinch(scale: Float) {
        val s = _state.value
        val ratio = CameraMath.pinchZoom(s.zoomRatio, scale, s.minZoom, s.maxZoom)
        camera?.cameraControl?.setZoomRatio(ratio)
        _state.update { it.copy(zoomRatio = ratio) }
    }

    /** Takes a still into scratch storage. */
    @MainThread
    suspend fun takePhoto(): CapturedShot {
        val file = workspace.newScratchFile("jpg")
        _state.update { it.copy(isCapturing = true) }
        return try {
            suspendCancellableCoroutine { cont ->
                imageCapture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(file).build(),
                    ContextCompat.getMainExecutor(context),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            cont.resume(CapturedShot(Uri.fromFile(file), isVideo = false))
                        }

                        override fun onError(exception: ImageCaptureException) {
                            file.delete()
                            cont.resumeWithException(IOException("capture failed", exception))
                        }
                    },
                )
            }
        } finally {
            _state.update { it.copy(isCapturing = false) }
        }
    }

    /** Hold-for-video start. */
    @MainThread
    @SuppressLint("MissingPermission")
    fun startVideo() {
        if (recording != null || !_state.value.videoAvailable) return
        val file = workspace.newScratchFile("mp4")
        videoFile = file
        videoDone = CompletableDeferred()
        var pending = videoCapture.output.prepareRecording(context, FileOutputOptions.Builder(file).build())
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        if (_state.value.hasFlash && _state.value.flash == FlashMode.ON) camera?.cameraControl?.enableTorch(true)
        recording = pending.start(ContextCompat.getMainExecutor(context), ::onVideoEvent)
        _state.update { it.copy(isRecording = true, recordedMs = 0) }
    }

    /** Hold-for-video release: returns the clip, or null if it failed. */
    @MainThread
    suspend fun stopVideo(): CapturedShot? {
        val done = videoDone ?: return null
        recording?.stop()
        recording = null
        return done.await()
    }

    @MainThread
    fun unbind() {
        recording?.close()
        recording = null
        videoFile?.delete()
        provider?.unbindAll()
        owner = null
        camera = null
    }

    private fun rebind() {
        val p = provider ?: return
        val lifecycleOwner = owner ?: return
        val base = if (_state.value.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val ext = extensions
        val modes = CaptureMode.entries.filter { it == CaptureMode.AUTO || ext?.isExtensionAvailable(base, it.extensionMode) == true }
        val mode = _state.value.mode.takeIf { it in modes } ?: CaptureMode.AUTO
        val selector = if (mode == CaptureMode.AUTO || ext == null) {
            base
        } else {
            ext.getExtensionEnabledCameraSelector(base, mode.extensionMode)
        }
        p.unbindAll()
        val withVideo = runCatching { p.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture, videoCapture) }
        val bound = withVideo.getOrNull() ?: try {
            p.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
        } catch (e: IllegalArgumentException) {
            SafeLogger.w(TAG, e) { "camera bind failed" }
            _state.update { it.copy(error = true) }
            return
        }
        camera = bound
        val zoom = bound.cameraInfo.zoomState.value
        val exposure = bound.cameraInfo.exposureState
        val step = exposure.exposureCompensationStep
        _state.update {
            it.copy(
                mode = mode,
                availableModes = modes.toImmutableSet(),
                videoAvailable = withVideo.isSuccess,
                hasFlash = bound.cameraInfo.hasFlashUnit(),
                zoomRatio = zoom?.zoomRatio ?: 1f,
                minZoom = zoom?.minZoomRatio ?: 1f,
                maxZoom = zoom?.maxZoomRatio ?: 1f,
                exposureIndex = exposure.exposureCompensationIndex,
                exposureMin = if (exposure.isExposureCompensationSupported) exposure.exposureCompensationRange.lower else 0,
                exposureMax = if (exposure.isExposureCompensationSupported) exposure.exposureCompensationRange.upper else 0,
                exposureStepNum = step.numerator,
                exposureStepDen = step.denominator.coerceAtLeast(1),
                bound = true,
                error = false,
            )
        }
    }

    private fun onVideoEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Status ->
                _state.update { it.copy(recordedMs = TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos)) }
            is VideoRecordEvent.Finalize -> {
                val file = videoFile
                val durationMs = TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos)
                val ok = !event.hasError() && file != null && file.length() > 0
                if (!ok) {
                    SafeLogger.w(TAG, event.cause) { "video capture failed: ${event.error}" }
                    file?.delete()
                }
                videoFile = null
                recording = null
                if (_state.value.hasFlash) camera?.cameraControl?.enableTorch(false)
                _state.update { it.copy(isRecording = false) }
                val shot = file?.takeIf { ok }?.let { CapturedShot(Uri.fromFile(it), isVideo = true, durationMs = durationMs) }
                videoDone?.complete(shot)
                videoDone = null
            }
            else -> Unit
        }
    }

    private companion object {
        const val TAG = "CameraEngine"
        const val FOCUS_RESET_S = 3L
    }
}

/** Awaits a Guava future on the main executor without pulling in the coroutines-guava artifact. */
internal suspend fun <T> ListenableFuture<T>.await(context: Context): T = suspendCancellableCoroutine { cont ->
    addListener(
        {
            try {
                cont.resume(get())
            } catch (e: java.util.concurrent.ExecutionException) {
                cont.resumeWithException(e.cause ?: e)
            }
        },
        ContextCompat.getMainExecutor(context),
    )
    cont.invokeOnCancellation { cancel(false) }
}
