package com.aether.core.webrtc.screenshare

import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.VideoFrame

/**
 * Keeps a shared screen that stands still alive. Android delivers a frame only when something on the display changes,
 * so without this a viewer whose first picture was lost, who joined late, or whose link paused the video sees nothing
 * until the presenter touches the phone, and a picture that was first sent coarsely never gets sharp.
 *
 * Repeats the last frame quickly for a moment after a change, then once a second: an unchanged frame costs next to
 * nothing to send. All calls run on the capture thread.
 */
internal class StillScreenRepeater(
    private val target: CapturerObserver,
    private val nanoTime: () -> Long,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    /** Makes the capturer deliver its last frame again. */
    private val repeatFrame: () -> Unit,
) : CapturerObserver {
    private var running = false
    private var repeats = 0
    private var asked = false
    private val repeat = Runnable {
        if (!running) return@Runnable
        repeats++
        asked = true
        repeatFrame()
        // The encoder may still hold the last frame, so that nothing came: ask again.
        schedule()
    }

    override fun onCapturerStarted(success: Boolean) {
        running = success
        target.onCapturerStarted(success)
    }

    override fun onCapturerStopped() {
        running = false
        removeCallbacks(repeat)
        target.onCapturerStopped()
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        if (asked) asked = false else repeats = 0
        // A repeated frame carries the time of the first one, and the encoder drops what is not newer.
        target.onFrameCaptured(VideoFrame(frame.buffer, frame.rotation, nanoTime()))
        if (running) schedule()
    }

    private fun schedule() {
        removeCallbacks(repeat)
        postDelayed(repeat, if (repeats < SHARPENING_REPEATS) SHARPENING_MS else STILL_MS)
    }

    companion object {
        const val SHARPENING_REPEATS = 5
        const val SHARPENING_MS = 200L
        const val STILL_MS = 1_000L
    }
}
