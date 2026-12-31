package com.aether.core.webrtc.screenshare

import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.VideoFrame

/**
 * Gets a screen capture going that Android left standing. The first releases of Android 14 begin to copy the screen
 * when the capture's display is switched on, and do nothing if that happens a moment before they know what to copy:
 * the capture then runs without ever giving a picture. Switching the display off and on makes them look again, which
 * is repeated until the first picture is there. The breaks get longer, as a busy system overlooks a short one.
 *
 * Everything but [onCapturerStarted] runs on the capture thread, as do the tasks.
 */
internal class CaptureStarter(
    private val target: CapturerObserver,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    private val switchDisplay: (on: Boolean) -> Unit,
) : CapturerObserver {
    private var started = false
    private var breakMs = FIRST_BREAK_MS
    private val switchOff = Runnable {
        if (started) return@Runnable
        switchDisplay(false)
        postDelayed(switchOn, breakMs)
        breakMs = (breakMs * 2).coerceAtMost(LONGEST_BREAK_MS)
    }

    // Also after a late picture, which came from before the display was off.
    private val switchOn: Runnable = Runnable {
        switchDisplay(true)
        waitForPicture()
    }

    private fun waitForPicture() = postDelayed(switchOff, PATIENCE_MS)

    override fun onCapturerStarted(success: Boolean) {
        target.onCapturerStarted(success)
        if (success) waitForPicture()
    }

    override fun onCapturerStopped() {
        removeCallbacks(switchOff)
        removeCallbacks(switchOn)
        target.onCapturerStopped()
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        started = true
        target.onFrameCaptured(frame)
    }

    companion object {
        const val PATIENCE_MS = 1_000L
        const val FIRST_BREAK_MS = 250L
        const val LONGEST_BREAK_MS = 2_000L
    }
}
