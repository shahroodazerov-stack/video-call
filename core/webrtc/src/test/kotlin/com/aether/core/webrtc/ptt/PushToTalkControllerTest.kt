package com.aether.core.webrtc.ptt

import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.group.GroupCallGrant
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.GroupDataMessage
import com.aether.core.webrtc.group.LiveKitGroupCall
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.testing.FakeIdentity
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import io.livekit.android.LiveKit
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import livekit.org.webrtc.FrameCryptorFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Floor-control glue of push-to-talk. The LiveKit room (native libwebrtc) is replaced through constructor mocking; the
 * test drives floor messages through the room's data channel and checks what the controller transmits and shows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushToTalkControllerTest {

    private val identity = FakeIdentity()
    private val localId = CallSessionController.participantId(identity.userId, identity.deviceId)
    private val roomState = MutableStateFlow(GroupCallState("01", GroupCallPhase.CONNECTING))
    private val data = MutableSharedFlow<GroupDataMessage>(extraBufferCapacity = 8)
    private val sent = mutableListOf<FloorMessage>()
    private val mic = mutableListOf<Boolean>()
    private val clock = FakeClock()

    @Before
    fun setUp() {
        mockkObject(PeerConnectionFactoryProvider.Companion)
        every { PeerConnectionFactoryProvider.initializeGlobals(any()) } returns Unit
        mockkStatic(FrameCryptorFactory::class)
        every { FrameCryptorFactory.createFrameCryptorKeyProvider(any(), any(), any(), any(), any(), any(), any()) } returns
            mockk(relaxed = true)
        mockkObject(LiveKit)
        every { LiveKit.create(any(), any(), any()) } returns mockk(relaxed = true)
        mockkConstructor(LiveKitGroupCall::class)
        every { anyConstructed<LiveKitGroupCall>().connect(any(), any()) } returns Job()
        every { anyConstructed<LiveKitGroupCall>().state } returns roomState
        every { anyConstructed<LiveKitGroupCall>().dataMessages } returns data
        every { anyConstructed<LiveKitGroupCall>().send(FloorMessage.TOPIC, any(), any()) } answers {
            sent += checkNotNull(FloorMessage.decode(secondArg()))
            Job()
        }
        every { anyConstructed<LiveKitGroupCall>().setMicEnabled(any()) } answers {
            mic += firstArg<Boolean>()
            Job()
        }
        every { anyConstructed<LiveKitGroupCall>().leave() } returns Job()
    }

    @After
    fun tearDown() = unmockkAll()

    private fun TestScope.controller(grantFails: Boolean = false) = PushToTalkController(
        context = ApplicationProvider.getApplicationContext(),
        tokens = { _, _ -> if (grantFails) error("no admission") else GroupCallGrant("wss://sfu", "token", ByteArray(8)) },
        identity = identity,
        keyDistributor = FakeKeyDistributor(),
        network = FakeNetworkSignals(),
        noiseSuppression = mockk(relaxed = true),
        privacy = { false },
        audioTaps = CallAudioTaps(),
        dispatchers = SingleAetherDispatchers(StandardTestDispatcher(testScheduler)),
        clock = clock,
    )

    @Test
    fun holdingTheButtonTakesTheFloorAndReleasingFreesIt() = runTest {
        val ptt = controller()
        ptt.join(byteArrayOf(0x0A, 0x0B), emptyList())
        testScheduler.runCurrent()
        assertEquals("0a0b", ptt.state.value.chatIdHex)
        roomState.value = roomState.value.copy(phase = GroupCallPhase.CONNECTED)
        testScheduler.runCurrent()
        assertTrue(ptt.state.value.connected)

        ptt.press()
        testScheduler.runCurrent()
        assertTrue(ptt.state.value.localTalking)
        assertEquals(localId, ptt.state.value.talkerId)
        assertTrue(sent.last() is FloorMessage.Take)
        assertEquals(listOf(true), mic)

        clock.advanceBy(300)
        testScheduler.advanceTimeBy(300)
        testScheduler.runCurrent()

        ptt.release()
        testScheduler.runCurrent()
        assertFalse(ptt.state.value.localTalking)
        assertNull(ptt.state.value.talkerId)
        assertTrue(sent.last() is FloorMessage.Release)
        assertEquals(false, mic.last())

        ptt.leave()
        testScheduler.runCurrent()
        assertNull(ptt.state.value.chatIdHex)
        verify { anyConstructed<LiveKitGroupCall>().leave() }
    }

    @Test
    fun pressingWhileSomeoneElseTalksIsRefused() = runTest {
        val ptt = controller()
        ptt.join(byteArrayOf(1), emptyList())
        testScheduler.runCurrent()
        data.emit(GroupDataMessage("peer:1", FloorMessage.TOPIC, FloorMessage.encode(FloorMessage.Take(1, clock.nowMillis()))))
        data.emit(GroupDataMessage("peer:1", "other.topic", byteArrayOf(1)))
        data.emit(GroupDataMessage("peer:1", FloorMessage.TOPIC, byteArrayOf(9)))
        testScheduler.runCurrent()
        assertEquals("peer:1", ptt.state.value.talkerId)
        assertFalse(ptt.state.value.localTalking)

        ptt.press()
        testScheduler.runCurrent()
        assertTrue(ptt.state.value.busy)
        assertTrue(mic.isEmpty())
        ptt.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun failedAdmissionLeavesTheChannelIdle() = runTest {
        val ptt = controller(grantFails = true)
        ptt.join(byteArrayOf(1), emptyList())
        testScheduler.runCurrent()
        ptt.press()
        ptt.release()
        testScheduler.runCurrent()
        assertNull(ptt.state.value.chatIdHex)
        assertTrue(sent.isEmpty())
    }
}
