package com.aether.core.webrtc.telecom

import android.os.ParcelUuid
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.VideoProfile
import com.aether.core.webrtc.session.CallQualityAccumulator
import com.aether.core.webrtc.session.CallQualitySummary
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.stats.LinkMetrics
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AetherConnectionCallbacksTest {

    private val events = mockk<TelecomCallEvents>(relaxed = true)
    private val registry = TelecomCallRegistry()

    @Before
    fun setUp() {
        registry.events = events
    }

    private fun connection(video: Boolean) =
        AetherConnection(TelecomCallInfo("call-1", "peer-1", "Ada", video = video, incoming = true), registry)

    @Test
    fun constructionConfiguresASelfManagedConnectionAndRegistersIt() {
        val video = connection(video = true)
        assertEquals(Connection.PROPERTY_SELF_MANAGED, video.connectionProperties and Connection.PROPERTY_SELF_MANAGED)
        assertTrue(video.connectionCapabilities and Connection.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL != 0)
        assertEquals(VideoProfile.STATE_BIDIRECTIONAL, video.videoState)
        assertEquals("Ada", video.callerDisplayName)
        assertEquals("peer-1", video.address.schemeSpecificPart)
        assertEquals(video, registry.connection("call-1"))

        val audio = connection(video = false)
        assertEquals(0, audio.connectionCapabilities and Connection.CAPABILITY_SUPPORTS_VT_LOCAL_BIDIRECTIONAL)
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, audio.videoState)
        audio.setVideo(true)
        assertEquals(VideoProfile.STATE_BIDIRECTIONAL, audio.videoState)
        audio.setVideo(false)
        assertEquals(VideoProfile.STATE_AUDIO_ONLY, audio.videoState)
    }

    @Test
    fun telecomCallbacksAreForwardedToTheEvents() {
        val c = connection(video = true)
        c.onShowIncomingCallUi()
        c.onAnswer()
        c.onAnswer(VideoProfile.STATE_AUDIO_ONLY)
        c.onReject()
        c.onReject(0)
        c.onDisconnect()
        c.onAbort()
        c.onSilence()
        c.onHold()
        assertEquals(Connection.STATE_HOLDING, c.state)
        c.onUnhold()
        assertEquals(Connection.STATE_ACTIVE, c.state)
        c.onMuteStateChanged(true)
        c.onCallEndpointChanged(CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID())))
        c.onCallEndpointChanged(CallEndpoint("BT", CallEndpoint.TYPE_BLUETOOTH, ParcelUuid(UUID.randomUUID())))
        c.onCallEndpointChanged(CallEndpoint("Ear", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID())))
        c.onCallEndpointChanged(CallEndpoint("Wired", CallEndpoint.TYPE_WIRED_HEADSET, ParcelUuid(UUID.randomUUID())))
        c.onCallEndpointChanged(CallEndpoint("Cast", CallEndpoint.TYPE_STREAMING, ParcelUuid(UUID.randomUUID())))
        c.onCallEndpointChanged(CallEndpoint("?", CallEndpoint.TYPE_UNKNOWN, ParcelUuid(UUID.randomUUID())))
        @Suppress("DEPRECATION")
        c.onCallAudioStateChanged(
            CallAudioState(true, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_SPEAKER or CallAudioState.ROUTE_EARPIECE),
        )

        verify { events.onShowIncomingCallUi("call-1") }
        verify { events.onAnswer("call-1", true) }
        verify { events.onAnswer("call-1", false) }
        verify(exactly = 2) { events.onReject("call-1") }
        verify(exactly = 2) { events.onDisconnect("call-1") }
        verify { events.onSilence("call-1") }
        verify { events.onHold("call-1", true) }
        verify { events.onHold("call-1", false) }
        // On API 34+ the legacy audio-state callback is ignored, so mute arrives exactly once.
        verify(exactly = 1) { events.onMuteRequested("call-1", true) }
        verify(exactly = 1) { events.onAudioEndpoint("call-1", TelecomAudioEndpoint.SPEAKER) }
        TelecomAudioEndpoint.entries.forEach { endpoint -> verify { events.onAudioEndpoint("call-1", endpoint) } }
    }

    @Test
    fun onlyAChangeOfTelecomsMuteIsPassedOn() {
        val c = connection(video = false)
        c.onMuteStateChanged(false)
        c.onMuteStateChanged(false)
        verify(exactly = 0) { events.onMuteRequested(any(), any()) }
        c.onMuteStateChanged(true)
        c.onMuteStateChanged(true)
        c.onMuteStateChanged(false)
        verify(exactly = 1) { events.onMuteRequested("call-1", true) }
        verify(exactly = 1) { events.onMuteRequested("call-1", false) }
    }

    @Test
    fun theChosenRouteWinsOverTelecomsFirstReport() {
        val ear = CallEndpoint("Ear", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID()))
        val speaker = CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID()))
        registry.prepare(TelecomCallInfo("call-1", "peer-1", "Ada", video = true, incoming = false))
        registry.requestRoute("call-1", TelecomAudioEndpoint.SPEAKER)
        val c = connection(video = true)
        c.onCallEndpointChanged(ear)
        verify(exactly = 0) { events.onAudioEndpoint(any(), any()) }
        c.onCallEndpointChanged(speaker)
        c.onCallEndpointChanged(ear)
        verify(exactly = 1) { events.onAudioEndpoint("call-1", TelecomAudioEndpoint.SPEAKER) }
        verify(exactly = 1) { events.onAudioEndpoint("call-1", TelecomAudioEndpoint.EARPIECE) }

        // A route Telecom does not have cannot hold back its reports.
        c.onAvailableCallEndpointsChanged(mutableListOf(ear, speaker))
        c.requestRoute(TelecomAudioEndpoint.BLUETOOTH)
        c.onCallEndpointChanged(speaker)
        verify(exactly = 2) { events.onAudioEndpoint("call-1", TelecomAudioEndpoint.SPEAKER) }
    }

    @Test
    fun stateTransitionsAreIdempotentAndDisconnectUnregisters() {
        val c = connection(video = false)
        c.markDialing()
        assertEquals(Connection.STATE_DIALING, c.state)
        c.markActive()
        c.markActive()
        assertEquals(Connection.STATE_ACTIVE, c.state)
        c.markDisconnected(DisconnectCause.LOCAL)
        assertEquals(Connection.STATE_DISCONNECTED, c.state)
        assertEquals(DisconnectCause.LOCAL, c.disconnectCause.code)
        assertNull(registry.connection("call-1"))
        c.markDisconnected(DisconnectCause.REMOTE)
        assertEquals(DisconnectCause.LOCAL, c.disconnectCause.code)
    }

    @Test
    fun callbacksWithoutRegisteredEventsAreNoOps() {
        registry.events = null
        val c = connection(video = false)
        c.onAnswer()
        c.onDisconnect()
        assertNotNull(registry.connection("call-1"))
        verify(exactly = 0) { events.onAnswer(any(), any()) }
    }

    @Test
    fun qualityAccumulatorAveragesLinkMetrics() {
        val empty = CallQualityAccumulator().summary()
        assertEquals(CallQualitySummary(null, null, null, null, null, 0, 0, false), empty)

        val acc = CallQualityAccumulator()
        acc.add(
            CallStatsSample(timestampMs = 1_000, audioBytesSent = 100, videoBytesSent = 50, bytesReceived = 70),
            metrics(sendBps = 32_000, audioBps = 32_000, rtt = null, up = 0.0, down = 0.0),
        )
        acc.add(
            CallStatsSample(timestampMs = 2_000, audioBytesSent = 300, videoBytesSent = 200, bytesReceived = 900, relayed = true),
            metrics(sendBps = 532_000, audioBps = 32_000, rtt = 80.0, up = 0.02, down = 0.04),
        )
        val summary = acc.summary()
        assertEquals(32, summary.avgAudioBitrateKbps)
        assertEquals(250, summary.avgVideoBitrateKbps)
        assertEquals(80, summary.avgRttMs)
        assertEquals(2f, checkNotNull(summary.packetLossPercent), 0.001f)
        assertEquals(500L, summary.bytesSent)
        assertEquals(900L, summary.bytesReceived)
        assertTrue(summary.relayed)
        assertTrue(checkNotNull(summary.mos) in 1f..4.5f)

        val audioOnly = CallQualityAccumulator().apply {
            add(CallStatsSample(timestampMs = 1), metrics(sendBps = 24_000, audioBps = 24_000, rtt = null, up = 0.0, down = 0.0))
        }.summary()
        assertNull(audioOnly.avgVideoBitrateKbps)
        assertNull(audioOnly.avgRttMs)
        assertEquals(false, audioOnly.relayed)
    }

    private fun metrics(sendBps: Long, audioBps: Long, rtt: Double?, up: Double, down: Double) = LinkMetrics(
        timestampMs = 0,
        availableOutgoingBps = null,
        uplinkLossFraction = up,
        downlinkLossFraction = down,
        sendBps = sendBps,
        receiveBps = 0,
        audioSendBps = audioBps,
        roundTripTimeMs = rtt,
        jitterMs = null,
    )
}
