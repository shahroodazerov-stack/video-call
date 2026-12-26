package com.aether.core.webrtc.pip

import app.cash.turbine.test
import com.aether.core.common.time.FakeClock
import com.aether.core.webrtc.R
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.notification.CallIntents
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PipAndBannerTest {
    private val icons = PipIcons(1, 2, 3)

    private fun state(phase: CallPhase, video: Boolean = true, muted: Boolean = false, connectedAt: Long? = null) = CallUiState(
        callId = "ab",
        peer = CallPeer(ByteArray(16), "Alex"),
        direction = CallDirectionKind.OUTGOING,
        phase = phase,
        videoCall = video,
        localVideoEnabled = video,
        remoteVideoActive = video,
        micMuted = muted,
        connectedAtMillis = connectedAt,
    )

    @Test
    fun `pip offers mute and hang up for live video calls only`() {
        val spec = CallPipSpec.of(state(CallPhase.CONNECTED), 1280, 720, icons)!!
        assertEquals(listOf(CallIntents.ACTION_TOGGLE_MUTE, CallIntents.ACTION_HANG_UP), spec.actions.map { it.action })
        assertEquals(R.string.webrtc_mute, spec.actions[0].title)
        assertEquals(1280 to 720, spec.aspectNumerator to spec.aspectDenominator)
        assertTrue(spec.autoEnter)
        assertEquals(R.string.webrtc_unmute, CallPipSpec.of(state(CallPhase.CONNECTED, muted = true), icons = icons)!!.actions[0].title)
        assertFalse(CallPipSpec.of(state(CallPhase.RECONNECTING), icons = icons)!!.autoEnter)
        assertNull(CallPipSpec.of(state(CallPhase.CONNECTED, video = false), icons = icons))
        assertNull(CallPipSpec.of(state(CallPhase.RINGING_LOCAL), icons = icons))
        assertNull(CallPipSpec.of(null, icons = icons))
    }

    @Test
    fun `pip aspect ratio is clamped to the platform limits`() {
        assertEquals(9 to 16, CallPipSpec.clampRatio(0, 0))
        assertEquals(239 to 100, CallPipSpec.clampRatio(3000, 100))
        assertEquals(100 to 239, CallPipSpec.clampRatio(100, 3000))
        assertEquals(720 to 1280, CallPipSpec.clampRatio(720, 1280))
    }

    @Test
    fun `banner shows status text and elapsed time`() {
        assertEquals(R.string.webrtc_status_ringing, CallBannerModel.of(state(CallPhase.RINGING_REMOTE), 0)!!.statusRes)
        assertNull(CallBannerModel.of(state(CallPhase.RINGING_LOCAL), 0))
        val live = CallBannerModel.of(state(CallPhase.CONNECTED, connectedAt = 1_000), 1_000 + 65_000)!!
        assertEquals("1:05", live.status)
        assertTrue(live.pulsing)
        assertFalse(CallBannerModel.of(state(CallPhase.ON_HOLD), 0)!!.pulsing)
        assertEquals("1:01:01", CallBannerModel.elapsed(3_661_000))
    }

    @Test
    fun `banner also leads back to a group call`() = runTest {
        val group = GroupCallState("aa", GroupCallPhase.CONNECTED, title = "Design crew", connectedAtMillis = 0)
        val banner = OngoingCallBanner(flowOf(null), FakeClock(startMillis = 5_000), flowOf(group)).banner.first()!!
        assertEquals(listOf("aa", "Design crew", "0:05"), listOf(banner.callId, banner.peerName, banner.status))
        assertNull(CallBannerModel.of(group.copy(phase = GroupCallPhase.ENDED), 0))
    }

    @Test
    fun `banner hides while the call screen is visible and ticks every second`() = runTest {
        val clock = FakeClock(startMillis = 0)
        val calls = MutableStateFlow<CallUiState?>(null)
        val banner = OngoingCallBanner(calls, clock)
        banner.banner.test {
            assertNull(awaitItem())
            calls.value = state(CallPhase.CONNECTED, connectedAt = 0)
            assertEquals("0:00", awaitItem()?.status)
            clock.advanceBy(1_000)
            advanceTimeBy(1_001)
            assertEquals("0:01", awaitItem()?.status)
            banner.setCallScreenVisible(true)
            assertNull(awaitItem())
            banner.setCallScreenVisible(false)
            assertEquals("0:01", awaitItem()?.status)
            calls.value = null
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }
}
