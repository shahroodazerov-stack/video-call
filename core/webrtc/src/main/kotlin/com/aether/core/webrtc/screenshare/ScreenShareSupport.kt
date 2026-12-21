package com.aether.core.webrtc.screenshare

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.content.ContextCompat
import io.livekit.android.audio.AudioBufferCallback
import io.livekit.android.audio.ScreenAudioCapturer
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/** Capture size for a display, fitted into 1920×1080 (or 1080×1920 in portrait) with even dimensions. */
object ScreenCaptureGeometry {
    const val MAX_LONG = 1920
    const val MAX_SHORT = 1080
    const val FPS = 10

    fun fit(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        if (displayWidth <= 0 || displayHeight <= 0) return MAX_LONG to MAX_SHORT
        val portrait = displayHeight > displayWidth
        val (maxW, maxH) = if (portrait) MAX_SHORT to MAX_LONG else MAX_LONG to MAX_SHORT
        val scale = minOf(1.0, maxW.toDouble() / displayWidth, maxH.toDouble() / displayHeight)
        return even(displayWidth * scale) to even(displayHeight * scale)
    }

    private fun even(v: Double): Int = ((v / 2).roundToInt() * 2).coerceAtLeast(2)
}

/** A user-approved screen capture: the `MediaProjectionManager.createScreenCaptureIntent()` result data. */
class ScreenShareRequest(val projectionData: Intent, val withSystemAudio: Boolean) {
    /** System audio (other apps' playback) needs Android 10+ and is limited to apps that allow capture. */
    @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
    val systemAudioSupported: Boolean get() = withSystemAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}

/**
 * Mixes captured system audio into the microphone stream of 1:1 calls (installed as the ADM's audio buffer callback).
 * Idle (pass-through) unless a [ScreenAudioCapturer] is attached while sharing.
 */
class ScreenAudioMixer : JavaAudioDeviceModule.AudioBufferCallback {
    @Volatile
    private var source: AudioBufferCallback? = null

    fun attach(context: Context, projection: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        source = ScreenAudioCapturer(projection)
        return true
    }

    fun detach() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) (source as? ScreenAudioCapturer)?.releaseAudioResources()
        source = null
    }

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long = source?.onBuffer(buffer, audioFormat, channelCount, sampleRate, bytesRead, captureTimeNs) ?: captureTimeNs
}
