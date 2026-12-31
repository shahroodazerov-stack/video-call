package com.aether.feature.calls.active

import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.feature.calls.testing.callState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CallScreenMapperTest {
    @Test
    fun incomingRingingIsTheAnswerScreen() {
        val model = CallScreenMapper.map(callState(CallPhase.RINGING_LOCAL, direction = CallDirectionKind.INCOMING), 0)
        assertEquals(CallStage.INCOMING, model.stage)
        assertTrue(model.incoming)
        assertFalse(model.controlsEnabled)
    }

    @Test
    fun voiceOnlySaverAndNetworkPauseHideVideo() {
        val video = callState(video = true)
        assertTrue(CallScreenMapper.map(video, 0).remoteVideoVisible)
        assertFalse(CallScreenMapper.map(video.copy(audioOnlySaver = true), 0).remoteVideoVisible)
        val paused = CallScreenMapper.map(video.copy(videoPausedByNetwork = true), 0)
        assertFalse(paused.localVideoOn)
        assertTrue(paused.weakSignal)
    }

    @Test
    fun aSharedScreenStaysVisibleOnAWeakLinkAndSoDoesTheReasonForNotSharing() {
        val watching = callState(video = true).copy(remoteScreenSharing = true)
        assertTrue(CallScreenMapper.map(watching, 0).remoteScreenSharing)
        assertTrue(CallScreenMapper.map(watching.copy(videoPausedByNetwork = true), 0).remoteVideoVisible)
        assertFalse(CallScreenMapper.map(watching.copy(audioOnlySaver = true), 0).remoteVideoVisible)
        assertFalse(CallScreenMapper.map(watching.copy(remoteVideoActive = false), 0).remoteVideoVisible)
        val refused = callState().copy(screenShareProblem = ScreenShareProblem.REFUSED)
        assertEquals(ScreenShareProblem.REFUSED, CallScreenMapper.map(refused, 0).screenShareProblem)
    }

    @Test
    fun elapsedOnlyWhileInProgress() {
        val connectedAt = 1_000_000L
        assertEquals("1:01:01", CallScreenMapper.map(callState(connectedAt = connectedAt), connectedAt + 3_661_000).elapsed)
        assertNull(CallScreenMapper.map(callState(CallPhase.CALLING), connectedAt).elapsed)
    }

    @Test
    fun peerIdIsTheHexAccountIdAndNoiseModePassesThrough() {
        val model = CallScreenMapper.map(callState(), 0, NoiseSuppressionMode.STUDIO_WIDE)
        assertEquals("0102030405060708090a0b0c0d0e0f10", model.peerId)
        assertEquals(NoiseSuppressionMode.STUDIO_WIDE, model.noiseMode)
    }

    @Test
    fun noiseChipCyclesThroughEveryMode() {
        assertEquals(NoiseSuppressionMode.VOICE_ISOLATION, NoiseSuppressionMode.STANDARD.next())
        assertEquals(NoiseSuppressionMode.STUDIO_WIDE, NoiseSuppressionMode.VOICE_ISOLATION.next())
        assertEquals(NoiseSuppressionMode.STANDARD, NoiseSuppressionMode.STUDIO_WIDE.next())
    }
}
