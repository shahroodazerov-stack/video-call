package com.aether.core.webrtc.screenshare

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import com.aether.core.common.log.SafeLogger
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.ScreenCapturerAndroid
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer

/** The size a screen capture needs: the display's, or that of the one app the user chose to share (Android 14+). */
internal class ScreenCaptureSizer(private var display: Pair<Int, Int>) {
    private var app: Pair<Int, Int>? = null
    val size: Pair<Int, Int> get() = (app ?: display).let { (w, h) -> ScreenCaptureGeometry.fit(w, h) }

    /** The phone was turned or unfolded. */
    fun onDisplay(width: Int, height: Int) {
        if (width > 0 && height > 0) display = width to height
    }

    /** What the system says is captured; the whole display is followed through [onDisplay] instead. */
    fun onContent(width: Int, height: Int) {
        if (width > 0 && height > 0) app = (width to height).takeIf { it != display }
    }
}

/**
 * Screen capture for a call, 1:1 and group alike: takes the display's own shape, follows it when the phone is turned,
 * and repeats a screen that stands still ([StillScreenRepeater]). [onStopped] runs when the system or the user ends the
 * capture outside the app. A capture consent is good for one instance, and an instance for one [startCapture].
 */
class CallScreenCapturer(
    private val context: Context,
    projectionData: Intent,
    private val onStopped: () -> Unit,
) : VideoCapturer {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val sizer = ScreenCaptureSizer(displaySize())
    private val capturer = ScreenCapturerAndroid(
        projectionData,
        object : MediaProjection.Callback() {
            override fun onStop() = onStopped()

            override fun onCapturedContentResize(width: Int, height: Int) = resize { sizer.onContent(width, height) }
        },
    )
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) displaySize().let { (w, h) -> resize { sizer.onDisplay(w, h) } }
        }
    }

    /** Resizes here, as the capture thread must never wait for the lock: whoever holds it may be waiting for that thread. */
    @Volatile private var sizing: HandlerThread? = null
    private var capturing = false
    private var captured: Pair<Int, Int> = sizer.size

    /** That of the display while it is switched off. */
    private var surface: Surface? = null

    /** What [startCapture] will capture. */
    val captureSize: Pair<Int, Int> get() = synchronized(this) { sizer.size }

    /** For the sound of other apps; `null` until the capture runs. */
    val mediaProjection: MediaProjection? get() = capturer.mediaProjection

    override fun initialize(helper: SurfaceTextureHelper, applicationContext: Context, observer: CapturerObserver) {
        val handler = helper.handler
        val repeater = StillScreenRepeater(
            target = observer,
            nanoTime = System::nanoTime,
            postDelayed = { task, delay -> handler.postDelayed(task, delay) },
            removeCallbacks = handler::removeCallbacks,
            repeatFrame = helper::forceFrame,
        )
        val starter = CaptureStarter(
            target = repeater,
            postDelayed = { task, delay -> handler.postDelayed(task, delay) },
            removeCallbacks = handler::removeCallbacks,
            switchDisplay = ::switchDisplay,
        )
        capturer.initialize(helper, applicationContext, starter)
    }

    /** A virtual display is on while it has a surface to draw on. Runs on the capture thread, which also releases it. */
    private fun switchDisplay(on: Boolean) {
        val display = capturer.virtualDisplay() ?: return
        if (on) {
            // A resize in between has already given it a new one.
            if (display.surface == null) display.surface = surface
            surface = null
        } else {
            SafeLogger.w(TAG) { "no picture of the screen yet, switching its display off and on" }
            surface = display.surface
            display.surface = null
        }
    }

    /**
     * The size and rate are the capturer's own. Throws a SecurityException when the consent was used or withdrawn, or
     * the call service does not have the mediaProjection type.
     */
    override fun startCapture(width: Int, height: Int, framerate: Int) = synchronized(this) {
        val thread = HandlerThread("AetherScreenSize").apply { start() }
        // First: the system reports the size of a shared app at once.
        sizing = thread
        captured = sizer.size
        try {
            capturer.startCapture(captured.first, captured.second, ScreenCaptureGeometry.FPS)
        } catch (e: RuntimeException) {
            sizing = null
            thread.quitSafely()
            throw e
        }
        capturing = true
        displays.registerDisplayListener(displayListener, Handler(thread.looper))
        // Turned while the capture was starting.
        displayListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
    }

    private fun resize(update: () -> Unit) {
        val handler = sizing?.looper?.let(::Handler) ?: return
        handler.post {
            synchronized(this) {
                update()
                val wanted = sizer.size
                if (!capturing || wanted == captured) return@post
                captured = wanted
                SafeLogger.d(TAG) { "screen capture now ${wanted.first}x${wanted.second}" }
                capturer.changeCaptureFormat(wanted.first, wanted.second, ScreenCaptureGeometry.FPS)
            }
        }
    }

    override fun stopCapture() = synchronized(this) {
        if (!capturing) return
        capturing = false
        displays.unregisterDisplayListener(displayListener)
        sizing?.quitSafely()
        sizing = null
        capturer.stopCapture()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit

    override fun dispose() {
        stopCapture()
        capturer.dispose()
    }

    override fun isScreencast(): Boolean = true

    @Suppress("DEPRECATION") // The replacement measures windows, and needs an activity or Android 11.
    private fun displaySize(): Pair<Int, Int> =
        Point().also { displays.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(it) }.let { it.x to it.y }

    private companion object {
        const val TAG = "ScreenCapture"
    }
}

/** The display it captures; libwebrtc has no way to ask for it. `null` when not capturing. */
internal fun ScreenCapturerAndroid.virtualDisplay(): VirtualDisplay? = try {
    virtualDisplayField.get(this) as VirtualDisplay?
} catch (e: ReflectiveOperationException) {
    SafeLogger.w("ScreenCapture", e) { "the capture's display is out of reach" }
    null
}

private val virtualDisplayField by lazy {
    ScreenCapturerAndroid::class.java.getDeclaredField("virtualDisplay").apply { isAccessible = true }
}
