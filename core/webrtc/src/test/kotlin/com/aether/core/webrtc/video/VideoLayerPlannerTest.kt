package com.aether.core.webrtc.video

import com.aether.core.webrtc.net.CallNetworkProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class VideoLayerPlannerTest {
    @Test
    fun `h264 on wifi is 3 layer simulcast 144p 360p 1080p`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(listOf("q", "h", "f"), plan.layers.map { it.rid })
        assertEquals(listOf(144, 360, 1080), plan.layers.map { it.height })
        assertEquals(listOf(10, 24, 30), plan.layers.map { it.maxFramerate })
        assertEquals(listOf(50_000, 300_000, 1_500_000), plan.layers.map { it.maxBitrateBps })
        assertEquals(listOf(256, 640, 1920), plan.layers.map { it.width })
        assertEquals(7.5, plan.layers[0].scaleResolutionDownBy, 1e-9)
        assertTrue(plan.isSimulcast)
        assertTrue(plan.layers.all { it.scalabilityMode == null })
    }

    @Test
    fun `h264 on 4G tops out at 720p30`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G)
        assertEquals(720, plan.topLayer()?.height)
        assertEquals(1280 to 720, plan.captureWidth to plan.captureHeight)
        assertEquals(5.0, plan.layers[0].scaleResolutionDownBy, 1e-9)
    }

    @Test
    fun `3G keeps only 144p to 240p at 10 to 15 fps`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.VP8, VideoContentKind.CAMERA, CallNetworkProfile.CONSTRAINED_3G)
        val active = plan.layers.filter { it.active }
        assertEquals(listOf(144, 240), active.map { it.height })
        assertTrue(active.all { it.maxFramerate in 10..15 })
        assertTrue(plan.totalMaxBitrateBps <= 200_000)
    }

    @ParameterizedTest
    @EnumSource(value = VideoCodecKind::class, names = ["VP9", "AV1"])
    fun `svc codecs use a single L3T3_KEY encoding`(codec: VideoCodecKind) {
        val plan = VideoLayerPlanner.plan(codec, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G)
        val layer = plan.layers.single()
        assertEquals("L3T3_KEY", layer.scalabilityMode)
        assertNull(layer.rid)
        assertEquals(1_850_000, layer.maxBitrateBps)
        assertEquals(720, layer.height)
        assertFalse(plan.isSimulcast)
    }

    @Test
    fun `2G and offline disable video`() {
        listOf(CallNetworkProfile.SURVIVAL_2G, CallNetworkProfile.OFFLINE).forEach { profile ->
            VideoContentKind.entries.forEach { content ->
                assertFalse(VideoLayerPlanner.plan(VideoCodecKind.VP9, content, profile).enabled)
            }
        }
    }

    @Test
    fun `screen share is 1080p at 10 fps maintaining resolution`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.VP9, VideoContentKind.SCREEN_SHARE, CallNetworkProfile.STANDARD_4G)
        val layer = plan.layers.single()
        assertEquals(1080, layer.height)
        assertEquals(1920, layer.width)
        assertEquals(10, layer.maxFramerate)
        assertEquals("L1T3", layer.scalabilityMode)
        assertEquals(DegradationMode.MAINTAIN_RESOLUTION, plan.degradation)
        val h264 = VideoLayerPlanner.plan(
            VideoCodecKind.H264,
            VideoContentKind.SCREEN_SHARE,
            CallNetworkProfile.UNLIMITED_WIFI,
        )
        assertNull(h264.layers.single().scalabilityMode)
    }

    @Test
    fun `camera prefers framerate in low light and balanced otherwise`() {
        val lowLight = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G, lowLight = true)
        assertEquals(DegradationMode.MAINTAIN_FRAMERATE, lowLight.degradation)
        assertEquals(
            DegradationMode.BALANCED,
            VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G).degradation,
        )
    }

    @Test
    fun `bitrate controller funds audio first and enables rungs bottom up`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, CallNetworkProfile.UNLIMITED_WIFI)
        val tight = VideoBitrateController.allocate(plan, availableOutgoingBps = 450_000, audioBps = 32_000)
        assertEquals(listOf(true, true, false), tight.layers.map { it.active })
        assertEquals(50_000, tight.layers[0].maxBitrateBps)
        assertEquals(300_000, tight.layers[1].maxBitrateBps)

        val starving = VideoBitrateController.allocate(plan, availableOutgoingBps = 80_000, audioBps = 16_000)
        assertEquals(listOf(true, false, false), starving.layers.map { it.active })

        val nothing = VideoBitrateController.allocate(plan, availableOutgoingBps = 20_000, audioBps = 16_000)
        assertFalse(nothing.enabled)

        val plenty = VideoBitrateController.allocate(plan, availableOutgoingBps = 10_000_000, audioBps = 64_000)
        assertEquals(plan.layers, plenty.layers)
    }

    @Test
    fun `bitrate controller clamps svc encoding`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.AV1, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G)
        val clamped = VideoBitrateController.allocate(plan, availableOutgoingBps = 400_000, audioBps = 32_000)
        assertEquals(308_000, clamped.layers.single().maxBitrateBps)
        val floor = VideoBitrateController.allocate(plan, availableOutgoingBps = 40_000, audioBps = 32_000)
        assertFalse(floor.enabled)
    }

    private fun screen(profile: CallNetworkProfile, captureShort: Int = 1080) =
        VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.SCREEN_SHARE, profile, captureShort = captureShort)

    @Test
    fun `a shared screen stays readable on 3G for a fraction of the data`() {
        val layer = screen(CallNetworkProfile.CONSTRAINED_3G).layers.single()
        assertEquals(720, layer.height)
        assertEquals(1.5, layer.scaleResolutionDownBy)
        assertEquals(5, layer.maxFramerate)
        assertEquals(300_000, layer.maxBitrateBps)
        val narrow = screen(CallNetworkProfile.CONSTRAINED_3G, captureShort = 600).layers.single()
        assertEquals(1.0, narrow.scaleResolutionDownBy, "a small capture is never enlarged")
        assertFalse(screen(CallNetworkProfile.SURVIVAL_2G).enabled)
    }

    @Test
    fun `the slideshow costs less than voice needs and keeps the size of the picture`() {
        val full = screen(CallNetworkProfile.STANDARD_4G)
        val slow = VideoLayerPlanner.slideshow(full)
        assertEquals(30_000, slow.layers.single().maxBitrateBps)
        assertEquals(2, slow.layers.single().maxFramerate)
        assertEquals(full.layers.single().scaleResolutionDownBy, slow.layers.single().scaleResolutionDownBy)
        assertEquals(full.degradation, slow.degradation)
    }

    @Test
    fun `a screen shared into a room has a readable layer for weak internet`() {
        val plan = VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, CallNetworkProfile.STANDARD_4G, captureShort = 864)
        assertEquals(listOf("q", "h", "f"), plan.layers.map { it.rid })
        assertEquals(listOf(1.6, 1.2, 1.0), plan.layers.map { it.scaleResolutionDownBy })
        assertEquals(listOf(100_000, 300_000, 1_200_000), plan.layers.map { it.maxBitrateBps })
        assertFalse(VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, CallNetworkProfile.SURVIVAL_2G).enabled)
    }

    @Test
    fun `on a slow link only the small layer of a shared screen changes`() {
        val plan = VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, CallNetworkProfile.STANDARD_4G)
        val slow = VideoLayerPlanner.smallestFirst(plan)
        assertEquals(plan.layers.drop(1), slow.layers.drop(1))
        assertTrue(slow.layers.first().maxBitrateBps <= 40_000)
    }
}
