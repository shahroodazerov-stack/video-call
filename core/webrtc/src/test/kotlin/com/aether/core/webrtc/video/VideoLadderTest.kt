package com.aether.core.webrtc.video

import com.aether.core.webrtc.net.CallNetworkProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoLadderTest {
    @Test
    fun `it starts small, and a fast link gets its picture within seconds`() {
        val ladder = VideoLadder()
        assertEquals(VideoSize.P144, ladder.size)
        assertEquals(600_000, ladder.maxBitrateBps, "or WebRTC would not test the link for more")
        assertFalse(ladder.onUplink(1_100_000))
        assertTrue(ladder.onUplink(1_100_000))
        assertEquals(VideoSize.P480, ladder.size)
    }

    @Test
    fun `a slower link makes the picture smaller at once`() {
        val ladder = VideoLadder()
        repeat(2) { ladder.onUplink(1_000_000) }
        assertTrue(ladder.onUplink(40_000))
        assertEquals(VideoSize.P144, ladder.size)
        assertEquals(VideoSize.P144.maxBitrateBps, ladder.maxBitrateBps)
        assertFalse(ladder.onUplink(40_000))
    }

    @Test
    fun `once it was slow, a faster link makes the picture larger step by step`() {
        val ladder = VideoLadder()
        repeat(2) { ladder.onUplink(1_000_000) }
        ladder.onUplink(40_000)
        val sizes = (1..20).map {
            ladder.onUplink(3_000_000)
            ladder.size
        }
        assertEquals(VideoSize.entries, sizes.distinct())
        assertEquals(listOf(3, 7, 11, 15, 19), sizes.indices.filter { it > 0 && sizes[it] != sizes[it - 1] })
    }

    @Test
    fun `an estimate that wavers around a step changes nothing`() {
        val ladder = VideoLadder()
        repeat(12) { ladder.onUplink(300_000) }
        assertEquals(VideoSize.P240, ladder.size)
        assertTrue((1..60).none { ladder.onUplink(if (it % 2 == 0) 320_000 else 380_000) })
    }

    @Test
    fun `what a size may send always reaches the next one`() {
        VideoSize.entries.zipWithNext { size, next ->
            assertTrue(size.maxBitrateBps * WEBRTC_HEADROOM + VOICE_BPS >= next.fromBps * 1.1, "$size to $next")
        }
    }

    @Test
    fun `the plan is cut to the size, in one layer`() {
        val plan = VideoLayerPlanner.plan(VideoCodecKind.VP8, VideoContentKind.CAMERA, CallNetworkProfile.STANDARD_4G)
        val small = plan.fittedTo(VideoSize.P144).layers.single()
        assertEquals(144, small.height)
        assertEquals(256, small.width)
        assertEquals(50_000, small.maxBitrateBps)
        assertEquals(7, small.maxFramerate)
        assertEquals(plan, plan.fittedTo(VideoSize.P720))
    }

    private companion object {
        /** WebRTC lets the estimate grow to this much of what is sent. */
        const val WEBRTC_HEADROOM = 1.5
        const val VOICE_BPS = 32_000
    }
}
