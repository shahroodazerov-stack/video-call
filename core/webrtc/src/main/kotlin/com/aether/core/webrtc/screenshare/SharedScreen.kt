package com.aether.core.webrtc.screenshare

import android.content.Context
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoFrame

/**
 * The capture of our screen for a group call. It outlives the room it is shown in: Android lets a consent be used for
 * one capture only, so one that ended with a lost room could not go on in the next without asking the user again.
 * Every room gets its own [source].
 */
class SharedScreen(
    private val context: Context,
    private val request: ScreenShareRequest,
    private val egl: () -> EglBase.Context = { roomEgl.eglBaseContext },
    private val onStopped: () -> Unit,
) {
    private val output = SwitchingObserver()
    private var capturer: CallScreenCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var closed = false

    val withSystemAudio: Boolean get() = request.systemAudioSupported

    /** Whether the screen is being captured, in a room or between two. */
    val running: Boolean get() = synchronized(this) { capturer != null }
    val captureSize: Pair<Int, Int>? get() = synchronized(this) { capturer?.captureSize }
    val mediaProjection get() = synchronized(this) { capturer?.mediaProjection }

    /** The screen as the camera of one room; the capture begins with the first one that starts. */
    fun source(): VideoCapturer = Source()

    private fun start() = synchronized(this) {
        check(!closed) { "no longer shared" }
        if (capturer != null) return
        val surface = SurfaceTextureHelper.create("AetherSharedScreen", egl())
        val screen = CallScreenCapturer(context, request.projectionData, onStopped)
        try {
            screen.initialize(surface, context, output)
            screen.startCapture(0, 0, 0)
        } catch (e: RuntimeException) {
            screen.dispose()
            surface.dispose()
            throw e
        }
        helper = surface
        capturer = screen
    }

    /** Ends the capture for good. */
    fun close() {
        val (screen, surface) = synchronized(this) {
            closed = true
            (capturer to helper).also {
                capturer = null
                helper = null
            }
        }
        screen?.dispose()
        surface?.dispose()
    }

    private inner class Source : VideoCapturer {
        private var observer: CapturerObserver? = null

        override fun initialize(helper: SurfaceTextureHelper?, applicationContext: Context?, observer: CapturerObserver) {
            this.observer = observer
        }

        override fun startCapture(width: Int, height: Int, framerate: Int) {
            val target = observer ?: return
            start()
            output.show(target)
        }

        override fun stopCapture() {
            observer?.let(output::hide)
        }

        override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit
        override fun dispose() = stopCapture()
        override fun isScreencast(): Boolean = true
    }

    companion object {
        /**
         * One for all rooms and kept for the process: a picture captured with it can be encoded in any of them. LiveKit
         * would otherwise make one per room and take it away with the room.
         */
        val roomEgl: EglBase by lazy { EglBase.create() }
    }
}

/** Passes frames to whichever room shows the screen now. Once [hide] returns, the room's video source may be freed. */
internal class SwitchingObserver : CapturerObserver {
    private var target: CapturerObserver? = null

    fun show(observer: CapturerObserver) = synchronized(this) {
        if (target === observer) return
        target?.onCapturerStopped()
        target = observer
        observer.onCapturerStarted(true)
    }

    fun hide(observer: CapturerObserver) = synchronized(this) {
        if (target !== observer) return
        target = null
        observer.onCapturerStopped()
    }

    override fun onCapturerStarted(success: Boolean) = Unit
    override fun onCapturerStopped() = Unit
    override fun onFrameCaptured(frame: VideoFrame) = synchronized(this) { target?.onFrameCaptured(frame) ?: Unit }
}
