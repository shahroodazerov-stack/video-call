package com.aether.core.webrtc.group

import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.time.FakeClock
import com.aether.core.webrtc.e2ee.useSenderKeyIndex
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.screenshare.SharedScreen
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import io.livekit.android.LiveKit
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import livekit.org.webrtc.FrameCryptorFactory
import livekit.org.webrtc.RTCStats
import livekit.org.webrtc.RTCStatsCollectorCallback
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.VideoCapturer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The camera on a network that is (or seems) too slow for video, and media keys as people join. LiveKit's room is mocked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveKitGroupCallTest {
    private val network = FakeNetworkSignals()
    private val clock = FakeClock()
    private val local = mockk<LocalParticipant>(relaxed = true)
    private val room = mockk<Room>(relaxed = true)

    @Before
    fun setUp() {
        mockkObject(PeerConnectionFactoryProvider.Companion)
        every { PeerConnectionFactoryProvider.initializeGlobals(any()) } returns Unit
        mockkStatic(FrameCryptorFactory::class)
        every { FrameCryptorFactory.createFrameCryptorKeyProvider(any(), any(), any(), any(), any(), any(), any()) } returns
            mockk(relaxed = true)
        every { room.localParticipant } returns local
        every { room.events } returns mockk { every { events } returns roomEvents }
        every { room.remoteParticipants } returns emptyMap()
        coEvery { local.setCameraEnabled(any()) } returns true
        mockkObject(LiveKit)
        every { LiveKit.create(any(), any(), any()) } returns room
        // As the real one: its result is always null.
        coEvery { room.connect(any(), any(), any()) } returns null
        mockkStatic(LiveKitPublisher::class)
        every { LiveKitPublisher.isConnected(any()) } answers { connected }
    }

    @After
    fun tearDown() = unmockkAll()

    private var connected = true
    private val roomEvents = MutableSharedFlow<RoomEvent>(extraBufferCapacity = 8)
    private val keys = FakeKeyDistributor()

    private fun TestScope.call(admits: suspend (String) -> Boolean = { true }) = LiveKitGroupCall(
        context = ApplicationProvider.getApplicationContext(),
        roomId = "01",
        grant = GroupCallGrant("wss://sfu", "token", ByteArray(8)),
        localParticipantId = "me:1",
        localName = "",
        keyDistributor = keys,
        network = network,
        noiseSuppression = mockk(relaxed = true),
        clock = clock,
        audioTaps = CallAudioTaps(),
        dispatcher = StandardTestDispatcher(testScheduler),
        admits = admits,
        eglBase = { null },
    )

    @Test
    fun cameraWaitsForANetworkThatCarriesVideo() = runTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val call = call()
        call.connect(video = true)
        testScheduler.runCurrent()
        assertTrue(call.state.value.cameraOn)
        coVerify(exactly = 0) { local.setCameraEnabled(true) }

        network.profile.value = CallNetworkProfile.STANDARD_4G
        testScheduler.runCurrent()
        coVerify(exactly = 1) { local.setCameraEnabled(true) }
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun theCameraGivesWayWhenTheUplinkGetsTooSlowAndComesBack() = runTest {
        var bps = 1_000_000.0
        every { room.getPublisherRTCStats(any()) } answers {
            val pair = mapOf("nominated" to true, "state" to "succeeded", "availableOutgoingBitrate" to bps)
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(
                RTCStatsReport(0, mapOf("P" to RTCStats(0, "candidate-pair", "P", pair))),
            )
        }
        every { local.isCameraEnabled } returns false
        coEvery { local.setCameraEnabled(any()) } answers {
            every { local.isCameraEnabled } returns firstArg()
            true
        }
        val call = call()
        call.connect(video = true)
        testScheduler.runCurrent()
        roomEvents.tryEmit(RoomEvent.Reconnected(room))
        ticks(5)
        assertTrue(local.isCameraEnabled)

        bps = 20_000.0
        ticks(6)
        assertFalse(local.isCameraEnabled)
        assertTrue("what the user chose stays", call.state.value.cameraOn)

        bps = 1_000_000.0
        ticks(12)
        assertTrue(local.isCameraEnabled)
        call.leave()
        testScheduler.runCurrent()
    }

    /** LiveKit's reconnecting may hang without a word: see `giveUpWhenStuck`. */
    @Test
    fun aRoomThatDoesNotComeBackIsGivenUpToBeJoinedAnew() = runTest {
        val call = call()
        call.connect(video = false)
        testScheduler.runCurrent()
        connected = false
        ticks(50)
        connected = true
        ticks(5)
        connected = false
        ticks(50)
        assertTrue("it had come back in between", call.state.value.isActive)

        ticks(12)
        assertEquals(GroupCallPhase.ENDED, call.state.value.phase)
        assertTrue(call.state.value.dropped)
        verify { room.disconnect() }
    }

    @Test
    fun aRoomThatNeverAnswersIsAFailedTry() = runTest {
        coEvery { room.connect(any(), any(), any()) } coAnswers { awaitCancellation() }
        val call = call()
        call.connect(video = false)
        ticks(61)
        assertEquals(GroupCallPhase.ENDED, call.state.value.phase)
        assertNotNull(call.state.value.error)
        verify { room.disconnect() }
    }

    private fun TestScope.ticks(seconds: Int) = repeat(seconds) {
        clock.advanceBy(1_000)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
    }

    @Test
    fun aNetworkTooSlowForAScreenSaysSoForAMoment() = runTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val call = call()
        call.connect(video = false)
        call.startScreenShare(mockk<SharedScreen>(relaxed = true))
        testScheduler.runCurrent()
        assertEquals(ScreenShareProblem.WEAK_NETWORK, call.state.value.screenShareProblem)
        assertFalse(call.state.value.screenSharing)
        testScheduler.advanceTimeBy(6_001)
        assertEquals(null, call.state.value.screenShareProblem)
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun aScreenFromALostRoomIsPublishedOnceTheNewOneCarriesVideo() = runTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val track = mockk<LocalVideoTrack>(relaxed = true)
        val screen = mockk<SharedScreen>(relaxed = true) {
            every { running } returns true
            every { withSystemAudio } returns false
            every { captureSize } returns (864 to 1920)
        }
        val options = slot<LocalVideoTrackOptions>()
        every { local.createVideoTrack(any(), any<VideoCapturer>(), capture(options), any()) } returns track
        coEvery { local.publishVideoTrack(any(), any(), any()) } returns false
        val call = call()
        call.connect(video = false)
        call.resumeScreenShare(screen)
        testScheduler.runCurrent()
        roomEvents.tryEmit(RoomEvent.Reconnected(room))
        testScheduler.advanceTimeBy(10_000)
        coVerify(exactly = 0) { local.publishVideoTrack(any(), any(), any()) }

        network.profile.value = CallNetworkProfile.CONSTRAINED_3G
        testScheduler.advanceTimeBy(1_001)
        coVerify(exactly = 1) { local.publishVideoTrack(any(), any(), any()) }
        assertFalse("the screen would be cropped", options.captured.captureParams.adaptOutputToDimensions)
        coEvery { local.publishVideoTrack(any(), any(), any()) } returns true
        testScheduler.advanceTimeBy(4_001)
        coVerify(exactly = 2) { local.publishVideoTrack(any(), any(), any()) }
        verify(exactly = 1) { track.dispose() }

        call.stopScreenShare()
        testScheduler.advanceTimeBy(10_000)
        verify { local.unpublishTrack(track) }
        coVerify(exactly = 2) { local.publishVideoTrack(any(), any(), any()) }
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun buttonsPressedWhileTheRoomConnectsAreNotUndone() = runTest {
        val call = call()
        call.setMicEnabled(false)
        call.setCameraEnabled(false)
        call.connect(video = true, micEnabled = true)
        testScheduler.runCurrent()
        coVerify(exactly = 0) { local.setMicrophoneEnabled(true) }
        coVerify(exactly = 0) { local.setCameraEnabled(true) }
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun theRoundTripOfTheCallCorrectsTheNetworkEstimate() = runTest {
        val pair = mapOf("nominated" to true, "state" to "succeeded", "currentRoundTripTime" to 0.005)
        every { room.getPublisherRTCStats(any()) } answers {
            val stats = RTCStats(0, "candidate-pair", "P", pair)
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(RTCStatsReport(0, mapOf("P" to stats)))
        }
        val call = call()
        call.connect(video = false)
        testScheduler.advanceTimeBy(1_001)
        assertEquals(listOf(5L), network.callRtts)
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun aMicrophoneTheServerIgnoresIsPublishedAgain() = runTest {
        var sent = 0
        every { room.getPublisherRTCStats(any()) } answers {
            sent += 50
            val stats = RTCStats(0, "outbound-rtp", "O", mapOf("kind" to "audio", "ssrc" to 1L, "packetsSent" to sent))
            firstArg<RTCStatsCollectorCallback>().onStatsDelivered(RTCStatsReport(0, mapOf("O" to stats)))
        }
        val ignored = mockk<LocalAudioTrack>(relaxed = true)
        val fresh = mockk<LocalAudioTrack>(relaxed = true)
        every { room.state } returns Room.State.CONNECTED
        every { local.isMicrophoneEnabled } returns true
        every { local.getTrackPublication(Track.Source.MICROPHONE) } returns mockk { every { track } returns ignored }
        every { local.createAudioTrack(any(), any()) } returns fresh
        every { local.audioTrackPublishDefaults } returns AudioTrackPublishDefaults()
        coEvery { local.publishAudioTrack(any(), any(), any()) } returns true
        val call = call()
        call.connect(video = false)
        try {
            testScheduler.advanceTimeBy(4_500)
            coVerify(exactly = 0) { local.publishAudioTrack(any(), any(), any()) }
            testScheduler.advanceTimeBy(1_000)
            coVerifyOrder {
                local.unpublishTrack(ignored, any())
                local.publishAudioTrack(fresh, any(), any())
            }
        } finally {
            // The call's timers would keep the test's clock busy for good.
            call.leave()
        }
        testScheduler.runCurrent()
    }

    @Test
    fun aNewKeyIsUsedOnlyOnceThoseListeningCanHaveIt() = runTest {
        mockkStatic("com.aether.core.webrtc.e2ee.LiveKitSenderKeyKt")
        val used = mutableListOf<Int>()
        every { any<E2EEManager>().useSenderKeyIndex(any(), capture(used)) } returns Unit
        val call = call()
        join("ann:1")
        call.connect(video = false)
        testScheduler.advanceTimeBy(300)
        val first = keys.sent.single().second.keyIndex
        assertEquals("nobody had an older key", first, used.last())

        join("ben:1")
        join("cat:1")
        testScheduler.advanceTimeBy(1_900)
        assertEquals("ann still hears us", first, used.last())
        testScheduler.advanceTimeBy(5_000)
        assertEquals(listOf("ann:1", "ben:1", "cat:1"), keys.sent.last().first)
        assertEquals("everyone hears us", keys.sent.last().second.keyIndex, used.last())
        assertTrue("two people joining together cost at most two keys", keys.sent.size <= 3)

        every { room.state } returns Room.State.DISCONNECTED
        used.clear()
        testScheduler.advanceTimeBy(2_000)
        assertEquals("what belonged to a lost room is being freed", emptyList<Int>(), used)
        call.leave()
        testScheduler.runCurrent()
    }

    private val others = LinkedHashMap<Participant.Identity, RemoteParticipant>()

    private fun join(id: String) {
        val identity = Participant.Identity(id)
        val participant = mockk<RemoteParticipant>(relaxed = true) {
            every { this@mockk.identity } returns identity
            every { trackPublications } returns emptyMap()
        }
        others[identity] = participant
        every { room.remoteParticipants } returns others.toMap()
        roomEvents.tryEmit(RoomEvent.ParticipantConnected(room, participant))
    }

    @Test
    fun aCameraSwitchedOffWhileItWaitsStaysOff() = runTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val call = call()
        call.connect(video = true)
        call.setCameraEnabled(false)
        testScheduler.runCurrent()
        network.profile.value = CallNetworkProfile.UNLIMITED_WIFI
        testScheduler.runCurrent()
        assertFalse(call.state.value.cameraOn)
        coVerify(exactly = 0) { local.setCameraEnabled(true) }
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun aCameraThatFailsShowsAsOff() = runTest {
        network.profile.value = CallNetworkProfile.UNLIMITED_WIFI
        coEvery { local.setCameraEnabled(true) } throws SecurityException("no camera permission")
        val call = call()
        call.connect(video = false)
        call.setCameraEnabled(true)
        testScheduler.runCurrent()
        assertFalse(call.state.value.cameraOn)

        coEvery { local.setCameraEnabled(true) } throws NotImplementedError()
        call.setCameraEnabled(true)
        testScheduler.runCurrent()
        assertFalse("a device without a camera", call.state.value.cameraOn)
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun aMemberRemovedFromTheGroupDuringTheCallGetsNoFurtherKey() = runTest {
        val members = mutableSetOf("ann:1", "ben:1")
        val call = call { it in members }
        join("ann:1")
        join("ben:1")
        call.connect(video = false)
        testScheduler.advanceTimeBy(11_000)
        assertEquals("nothing changed, so one key", 1, keys.sent.size)

        members -= "ben:1"
        testScheduler.advanceTimeBy(5_000)
        assertEquals(listOf("ann:1"), keys.sent.last().first)
        assertEquals(2, keys.sent.size)
        call.leave()
        testScheduler.runCurrent()
    }

    @Test
    fun removingTheOnlyOtherMemberSendsThemNothingMore() = runTest {
        val members = mutableSetOf("ben:1")
        val call = call { it in members }
        join("ben:1")
        call.connect(video = false)
        testScheduler.advanceTimeBy(6_000)
        members -= "ben:1"
        testScheduler.advanceTimeBy(11_000)
        assertEquals(1, keys.sent.size)
        call.leave()
        testScheduler.runCurrent()
    }
}
