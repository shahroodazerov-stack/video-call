package com.aether.core.webrtc.video

import com.aether.core.webrtc.ice.IceServerSpec
import com.aether.core.webrtc.ice.RtcConfigurationFactory
import com.aether.core.webrtc.net.CallNetworkProfile
import io.livekit.android.room.track.LocalVideoTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pure-Java parts of the libwebrtc API (no native library is loaded by these classes). */
class RtcParameterMappingTest {

    private fun layer(rid: String?, scale: Double, bps: Int, active: Boolean = true, svc: String? = null) =
        VideoLayer(rid, (1280 / scale).toInt(), (720 / scale).toInt(), scale, 30, bps, active, svc)

    private val simulcast = VideoSendPlan(
        VideoCodecKind.VP8,
        VideoContentKind.CAMERA,
        1280,
        720,
        30,
        listOf(layer("q", 4.0, 150_000), layer("h", 2.0, 500_000), layer("f", 1.0, 1_500_000)),
        DegradationMode.BALANCED,
    )

    /** RtpParameters is created by native code; its package-private constructor is invoked reflectively here. */
    private fun parameters(encodings: List<RtpParameters.Encoding>): RtpParameters {
        val ctor = RtpParameters::class.java.declaredConstructors.single { it.parameterCount == 6 }
        ctor.isAccessible = true
        return ctor.newInstance("tx", null, null, emptyList<Any>(), encodings, emptyList<Any>()) as RtpParameters
    }

    private fun sender(encodings: List<RtpParameters.Encoding>): Pair<RtpSender, () -> RtpParameters> {
        val params = parameters(encodings)
        val applied = slot<RtpParameters>()
        val sender = mockk<RtpSender> {
            every { parameters } returns params
            every { setParameters(capture(applied)) } returns true
        }
        return sender to { applied.captured }
    }

    @Test
    fun degradationModesMapOneToOne() {
        assertEquals(RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE, DegradationMode.MAINTAIN_FRAMERATE.toRtc())
        assertEquals(RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION, DegradationMode.MAINTAIN_RESOLUTION.toRtc())
        assertEquals(RtpParameters.DegradationPreference.BALANCED, DegradationMode.BALANCED.toRtc())
        assertEquals(RtpParameters.DegradationPreference.DISABLED, DegradationMode.DISABLED.toRtc())
    }

    @Test
    fun initEncodingsCarryEveryLayer() {
        val encodings = simulcast.toInitEncodings()
        assertEquals(listOf("q", "h", "f"), encodings.map { it.rid })
        assertEquals(1_500_000, encodings[2].maxBitrateBps)
        assertEquals(30, encodings[0].maxFramerate)
        assertEquals(4.0, encodings[0].scaleResolutionDownBy)
    }

    @Test
    fun simulcastPlanIsMatchedByRidAndMissingLayersAreDisabled() {
        val (sender, applied) = sender(
            listOf(RtpParameters.Encoding("f", true, 1.0), RtpParameters.Encoding("q", true, 4.0), RtpParameters.Encoding("x", true, 8.0)),
        )
        val plan = simulcast.copy(layers = simulcast.layers.take(2) + layer("f", 1.0, 1_200_000))
        assertTrue(sender.applyVideoPlan(plan))
        val result = applied()
        assertEquals(RtpParameters.DegradationPreference.BALANCED, result.degradationPreference)
        assertEquals(1_200_000, result.encodings[0].maxBitrateBps)
        assertEquals(150_000, result.encodings[1].maxBitrateBps)
        assertEquals(1_200_000, result.encodings[2].maxBitrateBps)
        val (twoEncodings, twoApplied) = sender(listOf(RtpParameters.Encoding(null, true, 1.0), RtpParameters.Encoding(null, true, 1.0)))
        twoEncodings.applyVideoPlan(simulcast.copy(layers = listOf(layer(null, 1.0, 900_000), layer(null, 1.0, 1))))
        twoEncodings.applyVideoPlan(simulcast.copy(layers = listOf(layer(null, 1.0, 900_000))))
        assertFalse(twoApplied().encodings[1].active)
    }

    @Test
    fun singleEncodingSenderUsesTheTopActiveLayerOrTurnsOff() {
        val (sender, applied) = sender(listOf(RtpParameters.Encoding("only", true, 1.0)))
        sender.applyVideoPlan(simulcast)
        assertEquals(1_500_000, applied().encodings.single().maxBitrateBps)
        assertEquals("only", applied().encodings.single().rid)

        val (off, offApplied) = sender(listOf(RtpParameters.Encoding("only", true, 1.0)))
        off.applyVideoPlan(simulcast.copy(layers = simulcast.layers.map { it.copy(active = false) }))
        assertFalse(offApplied().encodings.single().active)
    }

    @Test
    fun liveKitDefaultsFollowThePlan() {
        val defaults = simulcast.toLiveKitDefaults()
        assertEquals(1_500_000, defaults.videoEncoding?.maxBitrate)
        assertTrue(defaults.simulcast)
        assertEquals("VP8", defaults.videoCodec)
        val svc = VideoSendPlan(
            VideoCodecKind.VP9,
            VideoContentKind.SCREEN_SHARE,
            1920,
            1080,
            15,
            listOf(layer(null, 1.0, 2_000_000, svc = "L3T3_KEY")),
            DegradationMode.MAINTAIN_RESOLUTION,
        ).toLiveKitDefaults()
        assertEquals("L3T3_KEY", svc.scalabilityMode)
        val disabled = VideoSendPlan.disabled(VideoCodecKind.H264, VideoContentKind.CAMERA).toLiveKitDefaults()
        assertEquals(0, disabled.videoEncoding?.maxBitrate)
        assertNull(disabled.scalabilityMode)
    }

    @Test
    fun rtcConfigurationIsUnifiedPlanWithContinualGathering() {
        val servers = listOf(
            IceServerSpec(listOf("stun:stun.example.org")),
            IceServerSpec(listOf("turn:turn.example.org"), username = "u", password = "p"),
        )
        val config = RtcConfigurationFactory.create(servers, CallNetworkProfile.STANDARD_4G)
        assertEquals(PeerConnection.SdpSemantics.UNIFIED_PLAN, config.sdpSemantics)
        assertEquals(PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY, config.continualGatheringPolicy)
        assertEquals(PeerConnection.IceTransportsType.ALL, config.iceTransportsType)
        assertEquals(2, config.iceCandidatePoolSize)
        assertEquals("u", config.iceServers[1].username)

        val survival = RtcConfigurationFactory.create(servers, CallNetworkProfile.SURVIVAL_2G, relayOnly = true)
        assertEquals(PeerConnection.IceTransportsType.RELAY, survival.iceTransportsType)
        assertEquals(0, survival.iceCandidatePoolSize)
        assertEquals(100, survival.audioJitterBufferMaxPackets)
    }

    @Test
    fun tuningALayerLeavesTheServersChoiceOfLayersAlone() {
        val (sender, applied) = sender(
            listOf(RtpParameters.Encoding("q", true, 6.0), RtpParameters.Encoding("h", false, 3.0), RtpParameters.Encoding("f", true, 1.0)),
        )
        assertTrue(sender.tuneLayers(VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, CallNetworkProfile.STANDARD_4G)))
        val encodings = applied().encodings
        assertEquals(listOf(true, false, true), encodings.map { it.active })
        assertEquals(listOf(2.0, 1.5, 1.0), encodings.map { it.scaleResolutionDownBy })
        assertEquals(listOf(100_000, 300_000, 1_200_000), encodings.map { it.maxBitrateBps })
    }

    /** Fails when a LiveKit update moves what [applyLayers] reaches for. */
    @Test
    fun liveKitTracksStillHoldTheirTransceiver() {
        assertEquals(RtpTransceiver::class.java, LocalVideoTrack::class.java.getDeclaredField("transceiver").type)
    }
}
