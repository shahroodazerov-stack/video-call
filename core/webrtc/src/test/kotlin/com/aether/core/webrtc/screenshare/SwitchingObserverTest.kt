package com.aether.core.webrtc.screenshare

import io.mockk.mockk
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.VideoFrame
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SwitchingObserverTest {
    private class Room : CapturerObserver {
        val log = mutableListOf<String>()

        override fun onCapturerStarted(success: Boolean) {
            log += "start"
        }

        override fun onCapturerStopped() {
            log += "stop"
        }

        override fun onFrameCaptured(frame: VideoFrame) {
            log += "frame"
        }
    }

    @Test
    fun `one capture goes from room to room and never reaches one that is gone`() {
        val output = SwitchingObserver()
        val first = Room()
        val second = Room()
        val frame = mockk<VideoFrame>()
        output.onFrameCaptured(frame)
        output.show(first)
        output.onFrameCaptured(frame)
        output.hide(first)
        output.onFrameCaptured(frame)
        output.show(second)
        output.hide(first)
        output.onFrameCaptured(frame)
        assertEquals(listOf("start", "frame", "stop"), first.log)
        assertEquals(listOf("start", "frame"), second.log)
    }
}
