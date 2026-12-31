package com.aether.core.webrtc.screenshare

import io.mockk.every
import io.mockk.mockk
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.VideoFrame
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StillScreenRepeaterTest {
    private var now = 0L
    private var task: Pair<Runnable, Long>? = null
    private var asks = 0
    private var encoderBusy = false
    private val delivered = mutableListOf<Long>()
    private val target = object : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) = Unit
        override fun onCapturerStopped() = Unit
        override fun onFrameCaptured(frame: VideoFrame) {
            delivered += frame.timestampNs
        }
    }
    private val repeater: StillScreenRepeater = StillScreenRepeater(
        target = target,
        nanoTime = { now },
        postDelayed = { runnable, delay -> task = runnable to delay },
        removeCallbacks = { task = null },
        repeatFrame = {
            asks++
            if (!encoderBusy) screenChanged()
        },
    )

    /** Every frame carries the same stale time, as those of the surface texture do when nothing was drawn. */
    private fun screenChanged() {
        val buffer = mockk<VideoFrame.Buffer> {
            every { width } returns 2
            every { height } returns 2
        }
        repeater.onFrameCaptured(VideoFrame(buffer, 0, 7L))
    }

    private fun waitForRepeat(): Long {
        val (runnable, delay) = requireNotNull(task)
        task = null
        now += delay * 1_000_000
        runnable.run()
        return delay
    }

    @Test
    fun `a still screen is sent again, first quickly and then once a second, always with a newer time`() {
        repeater.onCapturerStarted(true)
        screenChanged()
        assertEquals(listOf(200L, 200L, 200L, 200L, 200L, 1_000L, 1_000L), List(7) { waitForRepeat() })
        assertEquals(8, delivered.size)
        assertEquals(delivered.distinct().sorted(), delivered)

        screenChanged()
        assertEquals(200L, waitForRepeat(), "a change is sharpened quickly again")
    }

    @Test
    fun `a frame the encoder still holds is asked for again`() {
        repeater.onCapturerStarted(true)
        screenChanged()
        encoderBusy = true
        waitForRepeat()
        waitForRepeat()
        assertEquals(2, asks)
        assertEquals(1, delivered.size)
        encoderBusy = false
        waitForRepeat()
        assertEquals(2, delivered.size)
    }

    @Test
    fun `nothing is repeated once the capture ends or when it never began`() {
        repeater.onCapturerStarted(false)
        screenChanged()
        assertNull(task)
        repeater.onCapturerStarted(true)
        screenChanged()
        assertTrue(task != null)
        repeater.onCapturerStopped()
        assertNull(task)
    }
}
