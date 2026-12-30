package com.aether.core.webrtc.screenshare

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.notification.CallServiceTypes
import com.aether.core.webrtc.video.DegradationMode
import com.aether.core.webrtc.video.VideoCodecKind
import com.aether.core.webrtc.video.VideoContentKind
import com.aether.core.webrtc.video.VideoLayerPlanner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ScreenShareTest {
    @Test
    fun `capture is fitted into 1080p keeping aspect and even sizes`() {
        assertEquals(1080 to 1920, ScreenCaptureGeometry.fit(1080, 1920))
        assertEquals(864 to 1920, ScreenCaptureGeometry.fit(1440, 3200))
        assertEquals(1920 to 864, ScreenCaptureGeometry.fit(3200, 1440))
        assertEquals(720 to 1280, ScreenCaptureGeometry.fit(720, 1280))
        assertEquals(1920 to 1080, ScreenCaptureGeometry.fit(0, 0))
        assertEquals(1350 to 1080, ScreenCaptureGeometry.fit(2000, 1600))
    }

    @Test
    fun `screen share plan is text friendly 10 fps and off on 2G`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.SCREEN_SHARE, CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(DegradationMode.MAINTAIN_RESOLUTION, plan.degradation)
        assertEquals(10, plan.topLayer()?.maxFramerate)
        assertEquals(1080, plan.topLayer()?.height)
        assertNull(VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.SCREEN_SHARE, CallNetworkProfile.SURVIVAL_2G).topLayer())
    }

    @Test
    fun `call service gains the mediaProjection type only while sharing`() {
        val sharing = CallServiceTypes.forCall(34, ringing = false, video = true, micGranted = true, cameraGranted = true, true)
        assertEquals(CallServiceTypes.MEDIA_PROJECTION, sharing and CallServiceTypes.MEDIA_PROJECTION)
        val normal = CallServiceTypes.forCall(34, ringing = false, video = true, micGranted = true, cameraGranted = true)
        assertEquals(0, normal and CallServiceTypes.MEDIA_PROJECTION)
        assertEquals(0, CallServiceTypes.forCall(28, false, true, true, true, screenSharing = true))
    }

    @Test
    fun `the capture follows a phone that is turned`() {
        val sizer = ScreenCaptureSizer(1080 to 2400)
        assertEquals(864 to 1920, sizer.size)
        sizer.onContent(1080, 2400)
        sizer.onDisplay(2400, 1080)
        assertEquals(1920 to 864, sizer.size, "the whole display was captured, so its new shape counts")
        sizer.onDisplay(0, 0)
        assertEquals(1920 to 864, sizer.size, "a display that is not there changes nothing")
    }

    @Test
    fun `the capture takes the shape of a single shared app`() {
        val sizer = ScreenCaptureSizer(1080 to 2400)
        sizer.onContent(1080, 1080)
        assertEquals(1080 to 1080, sizer.size)
        sizer.onDisplay(2400, 1080)
        assertEquals(1080 to 1080, sizer.size, "the app says itself when it changes")
        sizer.onContent(2400, 1080)
        assertEquals(1920 to 864, sizer.size)
    }
}
