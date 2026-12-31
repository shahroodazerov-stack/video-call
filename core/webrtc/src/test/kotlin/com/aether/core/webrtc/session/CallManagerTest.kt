package com.aether.core.webrtc.session

import android.content.Intent
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.time.FakeClock
import com.aether.core.common.toHex
import com.aether.core.proto.wire.CallSignal
import com.aether.core.proto.wire.callSignal
import com.aether.core.proto.wire.turnCredentials
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.GroupCallInfo
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.GroupCalls
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.ice.TurnCredentialProvider
import com.aether.core.webrtc.notification.CallNotificationKind
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.telecom.TelecomAudioEndpoint
import com.aether.core.webrtc.telecom.TelecomCallInfo
import com.aether.core.webrtc.testing.FakeAudioRouting
import com.aether.core.webrtc.testing.FakeIdentity
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import com.aether.core.webrtc.testing.FakePeerSessionFactory
import com.aether.core.webrtc.testing.FakeSignalingTransport
import com.google.protobuf.ByteString
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerTest {
    private val peerId = ByteArray(16) { 2 }
    private val clock = FakeClock()
    private val transport = FakeSignalingTransport { signal ->
        if (signal.hasTurnRequest()) {
            deliver(
                callSignal {
                    callId = signal.callId
                    turnCredentials = turnCredentials {
                        username = "1700003600:me"
                        password = "pw"
                        ttlS = 3600
                        uris += "turn:t.example:3478"
                    }
                },
            )
        }
    }
    private val factory = FakePeerSessionFactory()
    private val system = FakeSystem()
    private val ended = mutableListOf<EndedCall>()
    private var screening = CallScreening.RING
    private var callsAllowed = true

    class FakeSystem : CallSystemIntegration {
        val log = mutableListOf<String>()
        val notifications = mutableListOf<CallNotificationModel>()
        var telecomAvailable = true
        var refusing = false
        override fun reportIncoming(info: TelecomCallInfo): Boolean = telecomAvailable.also { log += "reportIncoming" }
        override fun placeOutgoing(info: TelecomCallInfo): Boolean = telecomAvailable.also { log += "placeOutgoing" }
        override fun markActive(callId: String) {
            check(!refusing) { "startForegroundService() not allowed" }
            log += "active"
        }
        override fun markVideo(callId: String, video: Boolean) {
            log += "video=$video"
        }
        val routes = mutableListOf<AudioRoute>()
        override fun setAudioRoute(callId: String, route: AudioRoute) {
            routes += route
        }
        override fun markDisconnected(callId: String, reason: CallEndReason) {
            check(!refusing) { "startForegroundService() not allowed" }
            log += "disconnected:$reason"
        }
        override fun showNotification(model: CallNotificationModel) {
            check(!refusing) { "startForegroundService() not allowed" }
            notifications += model
        }
        override fun clearNotification(callId: String) {
            log += "clearNotification"
        }
        override fun showCallWaiting(model: CallNotificationModel) {
            log += "waiting:${model.peerName}"
        }
        override fun clearCallWaiting(callId: String) {
            log += "clearWaiting"
        }
        var ringbackOn = false
        var screenOff = false
        override fun setRingback(on: Boolean) {
            ringbackOn = on
        }
        override fun setScreenOffAtEar(on: Boolean) {
            screenOff = on
        }
        override fun playBusyTone() {
            log += "busyTone"
        }
        override fun startRinging() {
            log += "ring"
        }
        override fun stopRinging() {
            log += "stopRing"
        }
        var projectionReady = true
        override suspend fun awaitScreenCaptureForeground(): Boolean = projectionReady.also { log += "awaitProjection" }
    }

    private val group = byteArrayOf(1, 2, 3)
    private val audio = FakeAudioRouting()

    private fun hex(callId: ByteArray) = callId.joinToString("") { "%02x".format(it) }
    private val link = CallLink("AbCdEfGhIjKlMnOpQrStUv", CallLink.newKey())
    private val groupCalls = object : GroupCalls {
        override val state = MutableStateFlow<GroupCallState?>(null)

        override fun join(room: CallRoom, title: String, displayName: String, video: Boolean, micOn: Boolean) {
            state.value =
                GroupCallState(room.id, GroupCallPhase.CONNECTING, title = title, room = room, cameraOn = video, micMuted = !micOn)
        }

        val invited = mutableListOf<ByteArray>()
        var offline = false

        override suspend fun newRoom(video: Boolean): CallRoom.Link = if (offline) throw IOException("offline") else CallRoom.Link(link)

        override fun invite(userId: ByteArray) {
            invited += userId
        }

        override fun leave() {
            state.value = null
        }
    }

    private fun TestScope.manager(): CallManager = CallManager(
        CallManagerDeps(
            transport = transport,
            peerSessionFactory = factory,
            turn = TurnCredentialProvider(transport, clock),
            network = FakeNetworkSignals(),
            keyDistributor = FakeKeyDistributor(),
            audioRouting = audio,
            identity = FakeIdentity(),
            peerResolver = object : CallPeerResolver {
                override suspend fun displayName(userId: ByteArray) = "Alex"

                override suspend fun screen(userId: ByteArray) = screening
            },
            system = system,
            clock = clock,
            ids = UlidGenerator(clock),
            dispatcher = StandardTestDispatcher(testScheduler),
            listeners = setOf(CallLifecycleListener { ended += it }),
            groupCalls = groupCalls,
            privacy = object : CallPrivacyPolicy {
                override suspend fun relayOnly() = false

                override val callsAllowed get() = this@CallManagerTest.callsAllowed
            },
            directory = { id ->
                GroupCallInfo("Design crew", "Me", listOf(peerId, FakeIdentity().userId)).takeIf { id.contentEquals(group) }
            },
        ),
        registry = null,
    ).also { it.start() }

    private fun managerTest(body: suspend TestScope.(CallManager) -> Unit): TestResult = runTest {
        val m = manager()
        runCurrent()
        try {
            body(m)
        } finally {
            m.activeCall.value?.fail()
            runCurrent()
        }
    }

    private fun incoming(callId: ByteArray, build: CallSignal.Builder.() -> Unit): CallSignal = CallSignal.newBuilder()
        .setCallId(ByteString.copyFrom(callId))
        .setFromUser(ByteString.copyFrom(peerId))
        .setFromDevice(4)
        .apply(build)
        .build()

    private fun offer(callId: ByteArray, video: Boolean = false) =
        incoming(callId) { setOffer(CallSignal.SdpOffer.newBuilder().setSdp("remote-offer").setVideo(video)) }

    @Test
    fun `an answer given the moment the call appears is not lost`() = managerTest { m ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { m.answer(m.activeCall.filterNotNull().first().callIdHex, false) }
        transport.deliver(offer(ByteArray(16) { 7 }))
        runCurrent()
        assertEquals(CallPhase.CONNECTING, m.callState.value?.phase)
        assertTrue(transport.sent.any { it.hasAnswer() })
    }

    @Test
    fun `while calls are not allowed none is placed or rung`() = managerTest { m ->
        callsAllowed = false
        m.startCall(peerId, video = false)
        runCurrent()
        assertNull(m.callState.value)
        transport.deliver(offer(ByteArray(16) { 7 }))
        runCurrent()
        assertNull(m.callState.value)
        assertEquals(CallSignal.HangupDetail.Reason.BUSY, transport.sent.last().hangup.reason)
        assertFalse("ring" in system.log)
    }

    @Test
    fun `a group call makes callers find the line busy until it is left for another call`() = managerTest { m ->
        groupCalls.join(CallRoom.Group(group), "Design crew", "Me", video = false)
        transport.deliver(offer(ByteArray(16) { 7 }))
        runCurrent()
        assertEquals(null, m.callState.value)
        assertEquals(CallSignal.HangupDetail.Reason.BUSY, transport.sent.last().hangup.reason)
        m.startCall(peerId, video = false)
        runCurrent()
        assertEquals(null, groupCalls.state.value)
        assertEquals(CallPhase.CALLING, m.callState.value?.phase)
    }

    private fun groupOffer(callId: ByteArray, groupId: ByteArray) =
        incoming(callId) { setOffer(CallSignal.SdpOffer.newBuilder().setGroupId(ByteString.copyFrom(groupId)).setVideo(true)) }

    @Test
    fun `answering a member who starts a group call joins the group's call`() = managerTest { m ->
        transport.deliver(groupOffer(ByteArray(16) { 7 }, group))
        runCurrent()
        assertEquals("Design crew (Alex)", m.callState.value?.peer?.displayName)
        assertEquals(CallPhase.RINGING_LOCAL, m.callState.value?.phase)
        transport.deliver(groupOffer(ByteArray(16) { 8 }, group))
        runCurrent()
        assertTrue(transport.sent.none { it.hasHangup() }, "two members starting at once is one call")

        m.answer(m.activeCall.value!!.callIdHex, withVideo = true)
        runCurrent()
        assertEquals(group.toHex(), groupCalls.state.value?.roomId)
        assertEquals(true, groupCalls.state.value?.cameraOn)
        assertTrue(transport.sent.last().hasAnswer(), "stops the other devices of this account")
        assertEquals(null, m.callState.value)
        assertTrue(factory.sessions.isEmpty())
        assertTrue(ended.isEmpty(), "the group call is logged when it ends")
    }

    private suspend fun TestScope.connected(m: CallManager) {
        transport.deliver(offer(ByteArray(16) { 7 }))
        runCurrent()
        m.answer(m.activeCall.value!!.callIdHex, withVideo = false)
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        m.onMuteRequested(m.activeCall.value!!.callIdHex, true)
        runCurrent()
    }

    @Test
    fun `adding a person takes both into a room and rings the new one`() = managerTest { m ->
        connected(m)
        val cleo = ByteArray(16) { 3 }
        m.addPerson(cleo)
        runCurrent()
        assertEquals(CallControlMessage.MoveTo(link), CallControlMessage.decode(factory.last.sentData.last()))
        assertNull(groupCalls.state.value, "waits until the peer is on its way")
        transport.deliver(incoming(ByteArray(16) { 7 }) { setHangup(CallSignal.HangupDetail.newBuilder()) })
        runCurrent()
        assertEquals(link.token, groupCalls.state.value?.roomId)
        assertEquals(true, groupCalls.state.value?.micMuted)
        assertArrayEquals(cleo, groupCalls.invited.single())
        assertEquals(CallEndReason.MOVED, ended.single().reason)
    }

    @Test
    fun `a peer who adds a person is followed into the room`() = managerTest { m ->
        connected(m)
        factory.last.events.tryEmit(PeerEvent.DataReceived(CallControlMessage.MoveTo(link).encode()))
        runCurrent()
        assertEquals(link.token, groupCalls.state.value?.roomId)
        assertEquals(true, groupCalls.state.value?.micMuted)
        assertTrue(transport.sent.last().hasHangup())
        assertNull(m.activeCall.value)
        assertEquals(CallEndReason.MOVED, ended.single().reason)
    }

    @Test
    fun `when both add a person at once they meet in one room`() = managerTest { m ->
        connected(m)
        m.addPerson(ByteArray(16) { 3 })
        runCurrent()
        val theirs = CallLink("ZyXwVuTsRqPoNmLkJiHgFe", CallLink.newKey())
        factory.last.events.tryEmit(PeerEvent.DataReceived(CallControlMessage.MoveTo(theirs).encode()))
        runCurrent()
        assertNull(groupCalls.state.value, "the lower account id keeps its room, so the peer comes here")
        transport.deliver(incoming(ByteArray(16) { 7 }) { setHangup(CallSignal.HangupDetail.newBuilder()) })
        runCurrent()
        assertEquals(link.token, groupCalls.state.value?.roomId)
    }

    @Test
    fun `the call goes on when nobody can be added`() = managerTest { m ->
        connected(m)
        groupCalls.offline = true
        m.addPerson(ByteArray(16) { 3 }).join()
        runCurrent()
        assertEquals(CallPhase.CONNECTED, m.callState.value?.phase)
        assertEquals(true, m.callState.value?.addFailed)
        assertNull(groupCalls.state.value)
    }

    @Test
    fun `ringing for a call link joins its room and malformed rooms never ring`() = managerTest { m ->
        fun ring(room: String) =
            incoming(ByteArray(16) { room.length.toByte() }) { setOffer(CallSignal.SdpOffer.newBuilder().setRoom(room)) }
        transport.deliver(ring("nonsense"))
        runCurrent()
        assertNull(m.activeCall.value)
        transport.deliver(ring(link.encoded()))
        runCurrent()
        m.answer(m.activeCall.value!!.callIdHex, withVideo = false)
        runCurrent()
        assertEquals(link.token, groupCalls.state.value?.roomId)
    }

    @Test
    fun `a group call this account does not belong to never rings`() = managerTest { m ->
        transport.deliver(groupOffer(ByteArray(16) { 7 }, byteArrayOf(9)))
        runCurrent()
        assertEquals(null, m.callState.value)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `telecom is told where the call plays`() = managerTest { m ->
        m.startCall(peerId, video = true)
        runCurrent()
        assertEquals(listOf(AudioRoute.SPEAKER), system.routes)
        m.onAudioEndpoint(m.activeCall.value!!.callIdHex, TelecomAudioEndpoint.EARPIECE)
        runCurrent()
        assertEquals(AudioRoute.EARPIECE, m.callState.value?.audioRoute)
    }

    @Test
    fun `incoming offer rings, answers, connects and is logged when hung up`() = managerTest { m ->
        val callId = ByteArray(16) { 7 }
        transport.deliver(offer(callId))
        runCurrent()
        val call = requireNotNull(m.activeCall.value)
        assertEquals(CallPhase.RINGING_LOCAL, m.callState.value?.phase)
        assertTrue("reportIncoming" in system.log)
        assertFalse("ring" in system.log, "Telecom drives the incoming UI via onShowIncomingCallUi")

        m.onShowIncomingCallUi(call.callIdHex)
        assertTrue("ring" in system.log)
        assertEquals(CallNotificationKind.INCOMING, system.notifications.last().kind)

        m.onAnswer(call.callIdHex, withVideo = false)
        runCurrent()
        assertTrue("stopRing" in system.log)
        assertTrue(factory.last.config.iceServers.isNotEmpty(), "TURN credentials fetched over signaling")
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertTrue("active" in system.log)
        assertEquals(CallNotificationKind.ONGOING, system.notifications.last().kind)

        m.onMuteRequested(call.callIdHex, true)
        runCurrent()
        assertEquals(true, m.callState.value?.micMuted)

        transport.deliver(incoming(callId) { setHangup(CallSignal.HangupDetail.newBuilder()) })
        runCurrent()
        assertNull(m.activeCall.value)
        assertNull(m.callState.value)
        assertTrue("disconnected:HANGUP_REMOTE" in system.log)
        assertTrue("clearNotification" in system.log)
        val log = ended.single()
        assertEquals(CallDirectionKind.INCOMING, log.direction)
        assertEquals(CallEndReason.HANGUP_REMOTE, log.reason)
        assertNotNull(log.connectedAtMillis)
    }

    @Test
    fun `system refusals neither freeze the call state nor keep a finished call active`() = managerTest { m ->
        val callId = ByteArray(16) { 7 }
        transport.deliver(offer(callId))
        runCurrent()
        val call = requireNotNull(m.activeCall.value)
        system.refusing = true

        m.onAnswer(call.callIdHex, withVideo = false)
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, m.callState.value?.phase)

        transport.deliver(incoming(callId) { setHangup(CallSignal.HangupDetail.newBuilder()) })
        runCurrent()
        assertNull(m.activeCall.value)
        assertNull(m.callState.value)
        assertTrue("clearNotification" in system.log)
        assertEquals(CallEndReason.HANGUP_REMOTE, ended.single().reason)
    }

    @Test
    fun `without telecom the manager rings itself`() = managerTest { _ ->
        system.telecomAvailable = false
        transport.deliver(offer(ByteArray(16) { 8 }))
        runCurrent()
        assertTrue("ring" in system.log)
    }

    @Test
    fun `a silenced caller is logged as missed without ringing or answering`() = managerTest { m ->
        screening = CallScreening.SILENCE
        transport.deliver(offer(ByteArray(16) { 3 }))
        runCurrent()
        assertEquals(null, m.activeCall.value)
        assertEquals(CallEndReason.MISSED, ended.single().reason)
        assertTrue(transport.sent.isEmpty(), "the caller learns nothing")
        assertTrue("ring" !in system.log && "reportIncoming" !in system.log)
    }

    @Test
    fun `a blocked caller leaves no ring, reply or history`() = managerTest { m ->
        screening = CallScreening.DROP
        transport.deliver(offer(ByteArray(16) { 4 }))
        runCurrent()
        assertEquals(null, m.activeCall.value)
        assertTrue(ended.isEmpty())
        assertTrue(transport.sent.isEmpty())
        assertTrue(system.log.isEmpty() && system.notifications.isEmpty())
    }

    private suspend fun TestScope.talking(m: CallManager, callId: ByteArray) {
        transport.deliver(offer(callId))
        runCurrent()
        m.answer(m.activeCall.value!!.callIdHex, withVideo = false)
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, m.callState.value?.phase)
    }

    @Test
    fun `a caller during a call waits, and answering ends the first call`() = managerTest { m ->
        val first = ByteArray(16) { 7 }
        val second = ByteArray(16) { 9 }
        talking(m, first)
        transport.deliver(offer(second))
        runCurrent()
        assertTrue("waiting:Alex" in system.log)
        assertTrue(transport.sent.none { it.hasHangup() }, "not turned away")
        assertTrue(m.activeCall.value!!.callId.contentEquals(first))

        m.answerWaiting(hex(second))
        runCurrent()
        assertTrue(m.activeCall.value!!.callId.contentEquals(second))
        assertEquals(CallPhase.CONNECTING, m.callState.value?.phase)
        assertTrue(transport.sent.any { it.hasHangup() && it.callId.toByteArray().contentEquals(first) })
        assertTrue(transport.sent.any { it.hasAnswer() && it.callId.toByteArray().contentEquals(second) })
        assertEquals("start", audio.log.last { it != "activate" && !it.startsWith("select") }, "audio is on again")
    }

    @Test
    fun `declining the waiting caller leaves the call alone`() = managerTest { m ->
        val first = ByteArray(16) { 7 }
        val second = ByteArray(16) { 9 }
        talking(m, first)
        transport.deliver(offer(second))
        runCurrent()
        m.decline(hex(second))
        runCurrent()
        assertEquals(CallSignal.HangupDetail.Reason.DECLINED, transport.sent.last().hangup.reason)
        assertTrue("stop" !in audio.log, "the running call keeps its audio")
        assertEquals(CallPhase.CONNECTED, m.callState.value?.phase)
        assertTrue("clearWaiting" in system.log)
    }

    @Test
    fun `the waiting caller rings when the call ends by itself`() = managerTest { m ->
        val first = ByteArray(16) { 7 }
        val second = ByteArray(16) { 9 }
        talking(m, first)
        transport.deliver(offer(second))
        runCurrent()
        m.hangUp(m.activeCall.value!!.callIdHex)
        runCurrent()
        assertTrue(m.activeCall.value!!.callId.contentEquals(second))
        assertEquals(CallPhase.RINGING_LOCAL, m.callState.value?.phase)
    }

    @Test
    fun `the caller hears ringing and the screen goes off at the ear`() = managerTest { m ->
        m.startCall(peerId, video = false)
        runCurrent()
        val call = m.activeCall.value!!
        assertTrue(!system.ringbackOn, "nothing rings yet")
        transport.deliver(incoming(call.callId) { setRinging(CallSignal.RingingNotice.getDefaultInstance()) })
        runCurrent()
        assertTrue(system.ringbackOn)
        m.selectAudioRoute(AudioRoute.EARPIECE)
        runCurrent()
        assertTrue(system.screenOff)
        m.selectAudioRoute(AudioRoute.SPEAKER)
        runCurrent()
        assertTrue(!system.screenOff)
        m.hangUp(call.callIdHex)
        runCurrent()
        assertTrue(!system.ringbackOn)
    }

    @Test
    fun `a caller who is turned down hears the busy tone`() = managerTest { m ->
        m.startCall(peerId, video = false)
        runCurrent()
        val declined = CallSignal.HangupDetail.newBuilder().setReason(CallSignal.HangupDetail.Reason.DECLINED)
        transport.deliver(incoming(m.activeCall.value!!.callId) { setHangup(declined) })
        runCurrent()
        assertTrue("busyTone" in system.log)
    }

    @Test
    fun `second caller gets BUSY and a missed-call log entry`() = managerTest { m ->
        val first = ByteArray(16) { 7 }
        val second = ByteArray(16) { 9 }
        transport.deliver(offer(first))
        runCurrent()
        transport.deliver(offer(second))
        runCurrent()
        val busy = transport.sent.last()
        assertEquals(CallSignal.HangupDetail.Reason.BUSY, busy.hangup.reason)
        assertTrue(busy.callId.toByteArray().contentEquals(second))
        assertEquals(4, busy.toDevice)
        assertEquals(CallEndReason.MISSED, ended.single().reason)
        assertTrue(m.activeCall.value!!.callId.contentEquals(first), "the first call keeps ringing")
    }

    @Test
    fun `outgoing call places through telecom and notification actions hang up`() = managerTest { m ->
        m.startCall(peerId, video = true)
        runCurrent()
        val call = requireNotNull(m.activeCall.value)
        assertTrue("placeOutgoing" in system.log)
        assertEquals(CallNotificationKind.OUTGOING, system.notifications.first().kind)
        val sentOffer = transport.sent.last { it.hasOffer() }
        assertTrue(sentOffer.offer.video)

        m.startCall(peerId, video = false)
        runCurrent()
        assertTrue(m.activeCall.value === call, "only one call at a time")

        m.hangUp(call.callIdHex)
        runCurrent()
        assertEquals(CallEndReason.CANCELLED, ended.single().reason)
        assertNull(m.activeCall.value)
    }

    @Test
    fun `telecom routes audio endpoints and ignores unknown call ids`() = managerTest { m ->
        transport.deliver(offer(ByteArray(16) { 7 }))
        runCurrent()
        val call = m.activeCall.value!!
        m.onAnswer(call.callIdHex, withVideo = false)
        runCurrent()
        m.onAudioEndpoint(call.callIdHex, TelecomAudioEndpoint.SPEAKER)
        runCurrent()
        assertEquals(AudioRoute.SPEAKER, m.callState.value?.audioRoute)
        m.onDisconnect("ffff")
        runCurrent()
        assertNotNull(m.activeCall.value)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun `screen share waits for the mediaProjection service type`() = managerTest { m ->
        m.startCall(peerId, video = true)
        runCurrent()
        val call = m.activeCall.value!!
        transport.deliver(incoming(call.callId) { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp("a")) })
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()

        system.projectionReady = false
        m.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        assertFalse(factory.last.sharing)
        assertFalse(system.notifications.last().screenSharing, "service reverted to call types")
        assertEquals(ScreenShareProblem.REFUSED, m.activeCall.value!!.state.value.screenShareProblem, "and the user told")

        system.projectionReady = true
        m.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        assertTrue(factory.last.sharing)
        assertTrue(system.notifications.last().screenSharing)
        m.stopScreenShare()
        runCurrent()
        assertFalse(system.notifications.last().screenSharing)
    }

    @Test
    fun `a refused capture gives its service type back and the notification can stop a running one`() = managerTest { m ->
        m.startCall(peerId, video = true)
        runCurrent()
        val call = m.activeCall.value!!
        transport.deliver(incoming(call.callId) { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp("a")) })
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()

        factory.last.shareSucceeds = false
        m.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        assertTrue(system.notifications.any { it.screenSharing }, "the type comes before the capture")
        assertFalse(system.notifications.last().screenSharing)

        factory.last.shareSucceeds = true
        m.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        m.stopScreenShare("ffff")
        runCurrent()
        assertTrue(factory.last.sharing)
        m.stopScreenShare(call.callIdHex)
        runCurrent()
        assertFalse(factory.last.sharing)
        assertFalse(system.notifications.last().screenSharing)
    }

    private fun hangup(callId: ByteArray, reason: CallSignal.HangupDetail.Reason) =
        incoming(callId) { setHangup(CallSignal.HangupDetail.newBuilder().setReason(reason)) }

    @Test
    fun `a caller who gave up while this phone was off becomes a missed call at the time of the call`() = managerTest { m ->
        val placed = clock.nowMillis() - 600_000
        val callId = UlidGenerator(FakeClock(placed)).next().toBytes()
        transport.deliver(hangup(callId, CallSignal.HangupDetail.Reason.TIMEOUT))
        transport.deliver(hangup(callId, CallSignal.HangupDetail.Reason.TIMEOUT))
        runCurrent()
        val missed = ended.single()
        assertEquals(CallEndReason.MISSED, missed.reason)
        assertEquals(placed, missed.startedAtMillis)
        assertNull(m.activeCall.value)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `a late hangup of a blocked caller or a refused call is not a missed call`() = managerTest { _ ->
        transport.deliver(hangup(ByteArray(16) { 1 }, CallSignal.HangupDetail.Reason.ANSWERED_ELSEWHERE))
        screening = CallScreening.DROP
        transport.deliver(hangup(ByteArray(16) { 2 }, CallSignal.HangupDetail.Reason.NORMAL))
        runCurrent()
        assertTrue(ended.isEmpty())
    }

    @Test
    fun `a peer reconnecting to a call that is over here is told so`() = managerTest { _ ->
        transport.deliver(
            callSignal {
                callId = ByteString.copyFrom(ByteArray(16) { 9 })
                fromUser = ByteString.copyFrom(peerId)
                fromDevice = 4
                iceRestart = CallSignal.IceRestartOffer.newBuilder().setSdp("restart").build()
            },
        )
        runCurrent()
        val told = transport.sent.single()
        assertEquals(CallSignal.HangupDetail.Reason.FAILED, told.hangup.reason)
        assertEquals(4, told.toDevice)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun `an offer and its hangup in one burst never leave the phone ringing`() = managerTest { m ->
        val callId = ByteArray(16) { 7 }
        transport.deliver(offer(callId))
        transport.deliver(hangup(callId, CallSignal.HangupDetail.Reason.NORMAL))
        transport.deliver(offer(callId))
        runCurrent()
        assertNull(m.activeCall.value)
        assertEquals(CallEndReason.MISSED, ended.single().reason)
    }
}
