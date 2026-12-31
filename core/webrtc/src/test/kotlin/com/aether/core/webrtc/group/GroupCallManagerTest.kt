package com.aether.core.webrtc.group

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.time.FakeClock
import com.aether.core.common.toHex
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.notification.CallForegroundController
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.screenshare.SharedScreen
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallLifecycleListener
import com.aether.core.webrtc.session.EndedCall
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.core.webrtc.testing.FakeIdentity
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import com.aether.core.webrtc.testing.FakeSignalingTransport
import io.livekit.android.LiveKit
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import livekit.org.webrtc.FrameCryptorFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The life of a group call around its (mocked, native) LiveKit room: notification, admission and the place in the room. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GroupCallManagerTest {
    private val group = byteArrayOf(0x0A, 0x0B)
    private val id = group.toHex()
    private val roomState = MutableStateFlow(GroupCallState(id, GroupCallPhase.CONNECTING))
    private val bob = ByteArray(16) { 2 }
    private val cleo = ByteArray(16) { 3 }
    private val transport = FakeSignalingTransport()
    private val shown = mutableListOf<CallNotificationModel>()
    private val stopped = mutableListOf<String>()
    private val ended = mutableListOf<EndedCall>()
    private val foreground = mockk<CallForegroundController> {
        every { show(capture(shown)) } returns Unit
        every { stop(capture(stopped)) } returns Unit
    }
    private val link = CallLink("AbCdEfGhIjKlMnOpQrStUv", CallLink.newKey())
    private val tokens = object : GroupCallTokenProvider {
        var full = false
        var refused = false
        val log = mutableListOf<String>()

        override suspend fun grant(room: CallRoom, video: Boolean): GroupCallGrant {
            log += "join"
            check(!full) { "room full" }
            if (refused) throw GroupCallRefused(IllegalStateException("removed"))
            return GroupCallGrant("wss://sfu", "token", ByteArray(8))
        }

        override suspend fun release(grant: GroupCallGrant) {
            log += "release"
        }

        override suspend fun newLink(video: Boolean) = link
    }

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
        every { anyConstructed<LiveKitGroupCall>().setMicEnabled(any()) } returns Job()
        every { anyConstructed<LiveKitGroupCall>().leave() } returns Job()
    }

    @After
    fun tearDown() = unmockkAll()

    private fun TestScope.manager() = GroupCallManager(
        context = mockk(relaxed = true),
        tokens = tokens,
        identity = FakeIdentity(),
        keyDistributor = FakeKeyDistributor(),
        network = FakeNetworkSignals(),
        noiseSuppression = mockk(relaxed = true),
        privacy = { false },
        dispatchers = SingleAetherDispatchers(StandardTestDispatcher(testScheduler)),
        clock = FakeClock(startMillis = 9_000),
        audioTaps = CallAudioTaps(),
        foreground = foreground,
        peers = mockk { coEvery { displayName(match { it.contentEquals(bob) }) } returns "Bob" },
        directory = { GroupCallInfo("Design crew", "Me", listOf(FakeIdentity().userId, bob, cleo)) },
        listeners = setOf(CallLifecycleListener { ended += it }),
        ringer = GroupCallRinger(transport, FakeIdentity(), UlidGenerator(FakeClock())),
    )

    @Test
    fun aCallKeepsItsNotificationUntilItIsLeftAndGivesItsPlaceBack() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        assertEquals("before anything answered", GroupCallPhase.CONNECTING, calls.state.value?.phase)
        runCurrent()
        assertEquals(setOf("Design crew"), shown.map { it.peerName }.toSet())
        shown.clear()
        roomState.value = roomState.value.copy(phase = GroupCallPhase.CONNECTED)
        runCurrent()
        assertEquals(9_000L, shown.last().connectedAtMillis)
        roomState.value = roomState.value.copy(micMuted = true)
        runCurrent()
        assertEquals(true, shown.last().muted)
        assertEquals(2, shown.size)

        calls.toggleMute("another call")
        calls.hangUp("another call")
        calls.toggleMute(id)
        verify(exactly = 1) { anyConstructed<LiveKitGroupCall>().setMicEnabled(true) }
        calls.hangUp(id)
        runCurrent()
        verify { anyConstructed<LiveKitGroupCall>().leave() }
        assertEquals(listOf(id), stopped)
        assertEquals(listOf("join", "release"), tokens.log)
        assertEquals(GroupCallPhase.ENDED, calls.state.value?.phase)
        assertNull(calls.active.value)
    }

    @Test
    fun startingACallRingsTheOtherMembersUntilTheStarterGivesUpAlone() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = true)
        runCurrent()
        assertTrue("not before the room is known to be empty", transport.sent.isEmpty())
        connectWith()
        assertEquals(listOf(bob, cleo).map { it.toHex() }, transport.sent.map { it.toUser.toByteArray().toHex() })
        assertEquals(2, transport.sent.map { it.callId }.toSet().size)
        transport.sent.forEach {
            assertEquals(id, it.offer.groupId.toByteArray().toHex())
            assertEquals(true, it.offer.video)
        }
        calls.leave()
        runCurrent()
        val hangups = transport.sent.drop(2)
        assertEquals(transport.sent.take(2).map { it.callId }, hangups.map { it.callId })
        assertEquals(setOf(CallSignal.HangupDetail.Reason.TIMEOUT), hangups.map { it.hangup.reason }.toSet())
        assertEquals(CallDirectionKind.OUTGOING, ended.single().direction)
        assertEquals(true, ended.single().group)
    }

    @Test
    fun joiningARunningCallRingsNobody() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        connectWith(GroupParticipant("${bob.toHex()}:2", "Bob", isLocal = false))
        assertTrue(transport.sent.isEmpty())
        // Being left alone later does not start the call again.
        connectWith()
        assertTrue(transport.sent.isEmpty())
        calls.leave()
        runCurrent()
        assertEquals(CallDirectionKind.INCOMING, ended.single().direction)
    }

    private fun TestScope.connectWith(vararg others: GroupParticipant) {
        val me = GroupParticipant("me", "Me", isLocal = true)
        roomState.value = GroupCallState(id, GroupCallPhase.CONNECTED, persistentListOf(me, *others))
        runCurrent()
    }

    @Test
    fun onlyMembersOfTheGroupAreGivenTheKey() {
        val info = GroupCallInfo("Design crew", "Me", listOf(bob))
        assertEquals(true, info.admits("${bob.toHex()}:2"))
        assertEquals(false, info.admits("${cleo.toHex()}:2"))
        assertEquals(false, info.admits(""))
    }

    @Test
    fun someoneAddedToALinkCallIsRungWithTheLinkAndNamedOnceIn() = runTest {
        val calls = manager()
        calls.invite(bob)
        calls.join(calls.newRoom(video = true), "Alex, Bob", "Me", video = true, micOn = false)
        runCurrent()
        assertTrue("nobody is a member of a link", transport.sent.isEmpty())
        verify { anyConstructed<LiveKitGroupCall>().connect(true, micEnabled = false) }
        calls.invite(bob)
        runCurrent()
        val ring = transport.sent.single()
        assertEquals(bob.toHex(), ring.toUser.toByteArray().toHex())
        assertEquals(link.encoded(), ring.offer.room)
        assertTrue(ring.offer.groupId.isEmpty)

        roomState.value = GroupCallState(
            id,
            GroupCallPhase.CONNECTED,
            persistentListOf(GroupParticipant("me", "Me", isLocal = true), GroupParticipant("${bob.toHex()}:2", "", isLocal = false)),
        )
        runCurrent()
        assertEquals(listOf("Me", "Bob"), calls.state.value?.participants?.map { it.displayName })
        calls.leave()
        runCurrent()
        assertTrue("answered, so nothing to cancel", transport.sent.none { it.hasHangup() })
        assertEquals(CallEndReason.HANGUP_LOCAL, ended.single().reason)
        assertEquals(9_000L, ended.single().connectedAtMillis)
    }

    @Test
    fun rejoiningWaitsUntilThePlaceIsGivenBack() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        calls.leave()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        assertEquals(listOf("join", "release", "join"), tokens.log)
        assertEquals(true, calls.state.value?.isActive)
        calls.leave()
        runCurrent()
    }

    @Test
    fun aRefusedJoinEndsTheCallWithAnError() = runTest {
        tokens.full = true
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        assertEquals(GroupCallPhase.ENDED, calls.state.value?.phase)
        assertEquals("Couldn't join the call", calls.state.value?.error)
        assertEquals(CallEndReason.FAILED, ended.single().reason)
        assertEquals(listOf(id), stopped)
    }

    @Test
    fun aLostRoomIsJoinedAgainUntilItWorks() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        roomState.value = roomState.value.copy(phase = GroupCallPhase.CONNECTED)
        runCurrent()
        tokens.full = true
        roomState.value = roomState.value.copy(phase = GroupCallPhase.ENDED, dropped = true)
        runCurrent()
        assertEquals(GroupCallPhase.RECONNECTING, calls.state.value?.phase)
        advanceTimeBy(1_100)
        assertEquals(GroupCallPhase.RECONNECTING, calls.state.value?.phase)
        tokens.full = false
        roomState.value = GroupCallState(id, GroupCallPhase.CONNECTED)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(GroupCallPhase.CONNECTED, calls.state.value?.phase)
        assertEquals(listOf("join", "release", "join", "join"), tokens.log)
        assertTrue(ended.isEmpty())
        calls.leave()
        runCurrent()
        assertEquals(1, ended.size)
    }

    @Test
    fun aRoomThatStaysUnreachableIsTriedUntilItIsBack() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        roomState.value = roomState.value.copy(phase = GroupCallPhase.CONNECTED)
        runCurrent()
        tokens.full = true
        roomState.value = roomState.value.copy(phase = GroupCallPhase.ENDED, dropped = true)
        advanceTimeBy(60 * 60_000L)
        assertEquals(GroupCallPhase.RECONNECTING, calls.state.value?.phase)
        assertTrue(ended.isEmpty())

        tokens.full = false
        roomState.value = GroupCallState(id, GroupCallPhase.CONNECTED)
        advanceTimeBy(16_000)
        assertEquals(GroupCallPhase.CONNECTED, calls.state.value?.phase)
        calls.leave()
        runCurrent()
        assertEquals(1, ended.size)
    }

    @Test
    fun aRoomThatRefusesForGoodEndsTheCall() = runTest {
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        roomState.value = roomState.value.copy(phase = GroupCallPhase.CONNECTED)
        runCurrent()
        tokens.refused = true
        roomState.value = roomState.value.copy(phase = GroupCallPhase.ENDED, dropped = true)
        advanceTimeBy(2_000)
        assertEquals(GroupCallPhase.ENDED, calls.state.value?.phase)
        assertEquals(1, ended.size)
    }

    /** A room that takes the screen, or refuses it as the capture would. */
    private fun screens(order: MutableList<String> = mutableListOf()) = object {
        var refusing = false
        var running = false

        init {
            mockkConstructor(SharedScreen::class)
            every { anyConstructed<SharedScreen>().running } answers { running }
            every { anyConstructed<SharedScreen>().close() } answers {
                running = false
                order += "close"
            }
            coEvery { foreground.awaitMediaProjectionType(any()) } answers {
                order += "type"
                true
            }
            every { anyConstructed<LiveKitGroupCall>().startScreenShare(any()) } answers {
                order += "capture"
                running = !refusing
                roomState.value = roomState.value.copy(screenShareProblem = ScreenShareProblem.REFUSED.takeIf { refusing })
                Job().apply { complete() }
            }
            every { anyConstructed<LiveKitGroupCall>().resumeScreenShare(any()) } answers {
                order += "resume"
                Job().apply { complete() }
            }
            every { anyConstructed<LiveKitGroupCall>().stopScreenShare() } returns Job()
        }
    }

    @Test
    fun aSharedScreenGetsItsServiceTypeFirstAndGivesItBackWhenRefused() = runTest {
        val order = mutableListOf<String>()
        val screens = screens(order)
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = true)
        runCurrent()
        connectWith()
        shown.clear()
        screens.refusing = true
        calls.startScreenShare(mockk())
        runCurrent()
        assertEquals(listOf("type", "capture", "close"), order)
        assertTrue(shown.first().screenSharing)
        assertEquals("nothing is captured, so the type goes", false, shown.last().screenSharing)

        screens.refusing = false
        calls.startScreenShare(mockk())
        runCurrent()
        assertTrue(shown.last().screenSharing)
        assertEquals(true, calls.state.value?.screenSharing)
        calls.stopScreenShare("another call")
        runCurrent()
        assertTrue(screens.running)
        calls.stopScreenShare(id)
        runCurrent()
        assertEquals(false, screens.running)
        assertEquals(false, shown.last().screenSharing)
        assertEquals(false, calls.state.value?.screenSharing)
        calls.leave()
        runCurrent()
    }

    @Test
    fun aSharedScreenGoesOnInTheRoomThatReplacesALostOneAndEndsWithTheCall() = runTest {
        val order = mutableListOf<String>()
        val screens = screens(order)
        val calls = manager()
        calls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        runCurrent()
        connectWith()
        calls.startScreenShare(mockk())
        runCurrent()
        shown.clear()
        roomState.value = roomState.value.copy(phase = GroupCallPhase.ENDED, dropped = true)
        runCurrent()
        assertEquals(GroupCallPhase.RECONNECTING, calls.state.value?.phase)
        assertEquals(true, calls.state.value?.screenSharing)
        roomState.value = GroupCallState(id, GroupCallPhase.CONNECTED)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("type", "capture", "resume"), order)
        assertTrue("Android ends a capture whose service loses the type", shown.all { it.screenSharing })
        assertEquals(true, calls.state.value?.screenSharing)

        calls.leave()
        runCurrent()
        assertEquals(false, screens.running)
    }
}
