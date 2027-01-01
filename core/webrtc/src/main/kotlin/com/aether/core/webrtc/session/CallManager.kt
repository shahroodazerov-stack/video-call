package com.aether.core.webrtc.session

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.hexToBytes
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.time.Clock
import com.aether.core.common.toHex
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.AudioRouting
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.GroupCallDirectory
import com.aether.core.webrtc.group.GroupCallManager
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.GroupCalls
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.ice.IceServerPlanner
import com.aether.core.webrtc.ice.TurnCredentialProvider
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.notification.CallActionHandler
import com.aether.core.webrtc.notification.CallNotificationKind
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.signaling.CallSignalingTransport
import com.aether.core.webrtc.telecom.TelecomAudioEndpoint
import com.aether.core.webrtc.telecom.TelecomCallEvents
import com.aether.core.webrtc.telecom.TelecomCallInfo
import com.aether.core.webrtc.telecom.TelecomCallRegistry
import com.google.protobuf.ByteString
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

/** Construction inputs of [CallManager] that tests replace wholesale. */
@Suppress("LongParameterList")
class CallManagerDeps(
    val transport: CallSignalingTransport,
    val peerSessionFactory: PeerSessionFactory,
    val turn: TurnCredentialProvider,
    val network: CallNetworkSignals,
    val keyDistributor: CallKeyDistributor,
    val audioRouting: AudioRouting,
    val identity: LocalCallIdentity,
    val peerResolver: CallPeerResolver,
    val system: CallSystemIntegration,
    val clock: Clock,
    val ids: UlidGenerator,
    val dispatcher: CoroutineDispatcher,
    val listeners: Set<CallLifecycleListener>,
    val timeouts: CallTimeouts = CallTimeouts(),
    val privacy: CallPrivacyPolicy = CallPrivacyPolicy.DIRECT_ALLOWED,
    val groupCalls: GroupCalls,
    val directory: GroupCallDirectory,
)

/**
 * Process-wide owner of 1:1 calls (Phase 149): routes incoming [CallSignal]s, creates [CallSessionController]s,
 * mirrors their state into Telecom, the CallStyle notification/foreground service and the ringer, and handles
 * actions from Telecom (headset, car, watch), notifications and PiP. `:feature:calls` observes [activeCall] /
 * [callState] and calls the control methods.
 */
@Singleton
class CallManager internal constructor(
    private val deps: CallManagerDeps,
    registry: TelecomCallRegistry?,
) : TelecomCallEvents, CallActionHandler {

    @Inject
    constructor(
        transport: CallSignalingTransport,
        peerSessionFactory: PeerSessionFactory,
        turn: TurnCredentialProvider,
        network: CallNetworkSignals,
        keyDistributor: CallKeyDistributor,
        audioRouting: AudioRouting,
        identity: LocalCallIdentity,
        peerResolver: CallPeerResolver,
        system: CallSystemIntegration,
        clock: Clock,
        ids: UlidGenerator,
        dispatchers: AetherDispatchers,
        listeners: Set<@JvmSuppressWildcards CallLifecycleListener>,
        registry: TelecomCallRegistry,
        privacy: CallPrivacyPolicy,
        groupCalls: GroupCallManager,
        directory: GroupCallDirectory,
    ) : this(
        CallManagerDeps(
            transport, peerSessionFactory, turn, network, keyDistributor, audioRouting, identity, peerResolver, system, clock, ids,
            dispatchers.default.limitedParallelism(1), listeners, privacy = privacy,
            groupCalls = groupCalls, directory = directory,
        ),
        registry,
    )

    private val scope = CoroutineScope(SupervisorJob() + deps.dispatcher)
    private val system: CallSystemIntegration = GuardedCallSystem(deps.system)
    private val _activeCall = MutableStateFlow<CallSessionController?>(null)
    val activeCall: StateFlow<CallSessionController?> = _activeCall.asStateFlow()
    private val _callState = MutableStateFlow<CallUiState?>(null)

    /** State of the current call, `null` when idle (drives the in-app ongoing-call banner too). */
    val callState: StateFlow<CallUiState?> = _callState.asStateFlow()
    private var listenJob: Job? = null
    private var startedAt = 0L

    /** A second caller, ringing quietly behind the running call. */
    private var waiting: CallSessionController? = null
    private var waitingJob: Job? = null

    /** Calls this device already showed, screened or logged, newest last; a hangup for any other call is a missed one. */
    private val known = LinkedHashSet<String>()

    init {
        registry?.events = this
        // From the current call's state alone, so a call taking over from another cannot be undone by the old one.
        scope.launch {
            _callState.map { it?.phase == CallPhase.RINGING_REMOTE }.distinctUntilChanged().collect { system.setRingback(it) }
        }
        scope.launch { _callState.map(::isAtEar).distinctUntilChanged().collect { system.setScreenOffAtEar(it) } }
    }

    /** A voice call on the earpiece, from dialling to the end: that is a phone held to the ear. */
    private fun isAtEar(state: CallUiState?): Boolean = state != null && state.isActive && !state.videoCall &&
        state.phase != CallPhase.RINGING_LOCAL && state.audioRoute == AudioRoute.EARPIECE

    /** Starts listening for call signals; call once from `Application.onCreate` after login. */
    fun start() {
        if (listenJob?.isActive == true) return
        listenJob = scope.launch { deps.transport.incoming.collect(::routeSafely) }
    }

    /** One malformed or unexpected signal is dropped; it must not end listening for every later call. */
    private suspend fun routeSafely(signal: CallSignal) {
        try {
            route(signal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "call signal dropped" }
        }
    }

    fun startCall(peerUserId: ByteArray, video: Boolean): Job = scope.launch {
        if (!deps.privacy.callsAllowed) return@launch
        if (_activeCall.value?.state?.value?.isActive == true) return@launch
        if (groupCall() != null) deps.groupCalls.leave()
        val peer = CallPeer(peerUserId, deps.peerResolver.displayName(peerUserId))
        val callId = deps.ids.next().toBytes().also(::remember)
        val controller = newController(callId, CallDirectionKind.OUTGOING, peer, video, remoteDevice = 0)
        if (!system.placeOutgoing(TelecomCallInfo(controller.callIdHex, peerUserId.hex(), peer.displayName, video, false))) {
            SafeLogger.w(TAG) { "telecom unavailable; continuing without system integration" }
        }
        system.showNotification(model(controller, CallNotificationKind.OUTGOING))
        controller.start()
    }

    // ------------------------------------------------------------------------------------- signal routing

    /** Runs to completion before the next signal: a hangup or candidate right behind its offer must find the call. */
    private suspend fun route(signal: CallSignal) {
        if (signal.payloadCase == CallSignal.PayloadCase.TURN_CREDENTIALS) return
        val callId = signal.callId.toByteArray()
        val active = _activeCall.value
        if (active != null && active.callId.contentEquals(callId)) {
            active.onSignal(signal)
            return
        }
        waiting?.takeIf { it.callId.contentEquals(callId) }?.let {
            it.onSignal(signal)
            return
        }
        when (signal.payloadCase) {
            CallSignal.PayloadCase.OFFER -> onIncomingOffer(signal, callId)
            CallSignal.PayloadCase.HANGUP -> onUnknownHangup(signal, callId)
            CallSignal.PayloadCase.ICE_RESTART -> endForPeer(signal)
            else -> Unit
        }
    }

    /**
     * The peer is still reconnecting to a call that is over here: it missed the hangup, or this app was restarted. It would
     * wait forever, so it is told again. As a failure: a plain hangup of an unknown call is taken for a missed call.
     */
    private suspend fun endForPeer(signal: CallSignal) {
        if (signal.fromUser.toByteArray().contentEquals(deps.identity.userId)) return
        val hangup = CallSignal.HangupDetail.newBuilder().setReason(CallSignal.HangupDetail.Reason.FAILED)
        deps.transport.send(
            CallSignal.newBuilder()
                .setCallId(signal.callId)
                .setFromUser(ByteString.copyFrom(deps.identity.userId))
                .setFromDevice(deps.identity.deviceId)
                .setToUser(signal.fromUser)
                .setToDevice(signal.fromDevice)
                .setHangup(hangup)
                .build(),
        )
    }

    /**
     * The caller gave up on a call this device never rang for (it was off, or offline past the offer's lifetime): the
     * gateway keeps the hangup, and it becomes a missed call.
     */
    private suspend fun onUnknownHangup(signal: CallSignal, callId: ByteArray) {
        val reason = signal.hangup.reason
        if (reason != CallSignal.HangupDetail.Reason.TIMEOUT && reason != CallSignal.HangupDetail.Reason.NORMAL) return
        val fromUser = signal.fromUser.toByteArray()
        if (fromUser.contentEquals(deps.identity.userId) || !remember(callId)) return
        if (deps.peerResolver.screen(fromUser) == CallScreening.DROP) return
        val peer = CallPeer(fromUser, deps.peerResolver.displayName(fromUser))
        val missed = CallSessionController(callId, CallDirectionKind.INCOMING, peer, false, sessionDeps(), signal.fromDevice)
        notifyEnded(missed, CallEndReason.MISSED, placedAt(callId))
    }

    /** When a call was placed: call ids are ULIDs made by the caller. Never later than now. */
    private fun placedAt(callId: ByteArray): Long {
        val now = deps.clock.nowMillis()
        return if (callId.size == Ulid.BYTES) Ulid.fromBytes(callId).timestampMillis.coerceAtMost(now) else now
    }

    /** False if [callId] was already known. */
    private fun remember(callId: ByteArray): Boolean {
        if (!known.add(callId.hex())) return false
        if (known.size > KNOWN_CALLS) known.remove(known.first())
        return true
    }

    private suspend fun onIncomingOffer(offer: CallSignal, callId: ByteArray) {
        if (!remember(callId)) return
        val fromUser = offer.fromUser.toByteArray()
        val room = roomOf(offer.offer)
        if (offer.offer.sdp.isEmpty() && room == null || room != null && isAt(room)) return
        var name = deps.peerResolver.displayName(fromUser)
        if (room is CallRoom.Group) {
            val group = deps.directory.find(room.groupId)
            if (group?.hasMember(fromUser) != true) return
            name = "${group.title} ($name)"
        }
        val peer = CallPeer(fromUser, name)
        val busy = _activeCall.value?.state?.value?.isActive == true || groupCall() != null
        if (!deps.privacy.callsAllowed || busy && !canWait(room)) {
            val video = offer.offer.video
            val rejecter = CallSessionController(callId, CallDirectionKind.INCOMING, peer, video, sessionDeps(), offer.fromDevice, room)
            rejecter.rejectBusy(offer)
            notifyEnded(rejecter, CallEndReason.MISSED, deps.clock.nowMillis())
            return
        }
        when (deps.peerResolver.screen(fromUser)) {
            CallScreening.DROP -> return
            CallScreening.SILENCE -> {
                val video = offer.offer.video
                val silenced =
                    CallSessionController(callId, CallDirectionKind.INCOMING, peer, video, sessionDeps(), offer.fromDevice, room)
                notifyEnded(silenced, CallEndReason.MISSED, deps.clock.nowMillis())
                return
            }
            CallScreening.RING -> Unit
        }
        if (busy) ringBehind(callId, peer, offer) else ringNow(callId, peer, offer, room)
    }

    private fun ringNow(callId: ByteArray, peer: CallPeer, offer: CallSignal, room: CallRoom?) {
        val controller = newController(callId, CallDirectionKind.INCOMING, peer, offer.offer.video, offer.fromDevice, offer, room)
        announceIncoming(controller)
    }

    private fun announceIncoming(controller: CallSessionController) {
        if (!system.reportIncoming(incomingInfo(controller))) {
            // Without Telecom (or when it refused) show our own incoming UI right away.
            onShowIncomingCallUi(controller.callIdHex)
        }
    }

    private fun incomingInfo(controller: CallSessionController) = TelecomCallInfo(
        controller.callIdHex,
        controller.peer.userId.hex(),
        controller.peer.displayName,
        controller.state.value.videoCall,
        true,
    )

    // ------------------------------------------------------------------------------------- call waiting

    /** One caller can wait, and only behind a 1:1 call that is talking. */
    private fun canWait(room: CallRoom?): Boolean {
        val phase = _activeCall.value?.state?.value?.phase
        return waiting == null && room == null && groupCall() == null &&
            (phase == CallPhase.CONNECTED || phase == CallPhase.RECONNECTING || phase == CallPhase.ON_HOLD)
    }

    private fun ringBehind(callId: ByteArray, peer: CallPeer, offer: CallSignal) {
        val video = offer.offer.video
        val next = CallSessionController(callId, CallDirectionKind.INCOMING, peer, video, sessionDeps(), offer.fromDevice)
        next.waiting = true
        next.ring(offer)
        waiting = next
        system.showCallWaiting(model(next, CallNotificationKind.INCOMING))
        val rangAt = deps.clock.nowMillis()
        waitingJob = scope.launch {
            val ended = next.state.first { it.phase == CallPhase.ENDED }
            takeWaiting()
            notifyEnded(next, ended.endReason ?: CallEndReason.FAILED, rangAt)
        }
    }

    /** The waiting call, which from now on is no longer waiting. */
    private fun takeWaiting(): CallSessionController? {
        val next = waiting ?: return null
        waiting = null
        system.clearCallWaiting(next.callIdHex)
        return next
    }

    /** Makes the waiting call the current one; its watcher is no longer needed. */
    private fun promoteWaiting(): CallSessionController? {
        val next = takeWaiting() ?: return null
        waitingJob?.cancel()
        startedAt = deps.clock.nowMillis()
        _activeCall.value = next
        observe(next)
        return next
    }

    override fun answerWaiting(callId: String) {
        scope.launch {
            val running = _activeCall.value
            if (waiting?.callIdHex != callId) return@launch
            val next = promoteWaiting() ?: return@launch
            // Before the other call's notification goes: the service stays up, which the background could not restart.
            system.showNotification(model(next, CallNotificationKind.ONGOING))
            running?.hangUp()?.join()
            if (groupCall() != null) deps.groupCalls.leave()
            next.takeAudio()
            if (!system.reportIncoming(incomingInfo(next))) SafeLogger.w(TAG) { "telecom unavailable for the waiting call" }
            // Voice only: the camera is never turned on from a notification.
            next.answer(withVideo = false)
        }
    }

    private fun groupCall(): GroupCallState? = deps.groupCalls.state.value?.takeIf { it.isActive }

    private fun roomOf(offer: CallSignal.SdpOffer): CallRoom? = when {
        !offer.groupId.isEmpty -> CallRoom.Group(offer.groupId.toByteArray())
        offer.room.isNotEmpty() -> CallLink.parse(offer.room)?.let(CallRoom::Link)
        else -> null
    }

    /** Already in the room, or ringing for it because two members started the group's call at once. */
    private fun isAt(room: CallRoom): Boolean = groupCall()?.roomId == room.id ||
        _activeCall.value?.takeIf { it.state.value.isActive }?.room?.id == room.id

    private fun newController(
        callId: ByteArray,
        direction: CallDirectionKind,
        peer: CallPeer,
        video: Boolean,
        remoteDevice: Int,
        ringFor: CallSignal? = null,
        room: CallRoom? = null,
    ): CallSessionController {
        val controller = CallSessionController(callId, direction, peer, video, sessionDeps(), remoteDevice, room)
        startedAt = deps.clock.nowMillis()
        // Before anyone can see the call: an answer that overtakes the offer finds nothing to answer and is lost.
        ringFor?.let(controller::ring)
        _activeCall.value = controller
        observe(controller)
        return controller
    }

    private fun sessionDeps() = CallSessionDeps(
        transport = deps.transport,
        peerSessionFactory = deps.peerSessionFactory,
        iceServers = { id ->
            val own = deps.privacy.ownRelayUrls()
            val credentials = deps.turn.get(id)
            if (own.isEmpty()) IceServerPlanner.plan(credentials) else IceServerPlanner.ownRelay(own, credentials)
        },
        network = deps.network,
        keyDistributor = deps.keyDistributor,
        audioRouting = deps.audioRouting,
        identity = deps.identity,
        clock = deps.clock,
        dispatcher = deps.dispatcher,
        timeouts = deps.timeouts,
        relayOnly = deps.privacy::relayOnly,
    )

    private fun observe(controller: CallSessionController) {
        val started = startedAt
        scope.launch {
            var previous: CallUiState? = null
            controller.state.collect { state ->
                _callState.value = state
                onTransition(controller, previous, state, started)
                previous = state
            }
        }
        scope.launch { controller.moves.collect { follow(controller, it) } }
        scope.launch {
            controller.state.mapNotNull { it.audioRoute }.distinctUntilChanged().collect { system.setAudioRoute(controller.callIdHex, it) }
        }
        scope.launch {
            controller.state.map { Triple(it.micMuted, it.phase, it.screenSharing) }.distinctUntilChanged().collect { (_, phase, _) ->
                if (phase == CallPhase.CONNECTED || phase == CallPhase.RECONNECTING || phase == CallPhase.ON_HOLD) {
                    system.showNotification(model(controller, CallNotificationKind.ONGOING))
                }
            }
        }
    }

    private fun onTransition(controller: CallSessionController, before: CallUiState?, after: CallUiState, startedAt: Long) {
        if (before?.phase == CallPhase.RINGING_LOCAL && after.phase != CallPhase.RINGING_LOCAL) system.stopRinging()
        if (after.phase == CallPhase.CONNECTED && before?.phase != CallPhase.CONNECTED) system.markActive(controller.callIdHex)
        if (before != null && before.videoCall != after.videoCall) system.markVideo(controller.callIdHex, after.videoCall)
        if (after.phase == CallPhase.ENDED && before?.phase != CallPhase.ENDED) {
            val reason = after.endReason ?: CallEndReason.FAILED
            system.stopRinging()
            system.markDisconnected(controller.callIdHex, reason)
            system.clearNotification(controller.callIdHex)
            val refused = reason == CallEndReason.BUSY || reason == CallEndReason.DECLINED
            if (refused && controller.direction == CallDirectionKind.OUTGOING) system.playBusyTone()
            notifyEnded(controller, reason, startedAt)
            // Already replaced when the waiting call was answered: its state is the one to keep.
            if (_activeCall.value !== controller) return
            _activeCall.value = null
            _callState.value = null
            // The call ended by itself while another waited: that one now rings like any incoming call.
            // A call that moved into a room is still going on there, so the other one goes on waiting.
            if (reason != CallEndReason.MOVED) promoteWaiting()?.let { next ->
                next.takeAudio()
                announceIncoming(next)
            }
        }
    }

    private fun notifyEnded(controller: CallSessionController, reason: CallEndReason, startedAt: Long) {
        // Answered by joining the room, whose own call is logged when it ends.
        if (controller.room != null && reason == CallEndReason.MOVED) return
        val state = controller.state.value
        val ended = EndedCall(
            callId = controller.callIdHex,
            peer = controller.peer,
            direction = controller.direction,
            video = state.videoCall,
            reason = reason,
            startedAtMillis = startedAt,
            connectedAtMillis = state.connectedAtMillis,
            endedAtMillis = deps.clock.nowMillis(),
            quality = controller.quality.summary(),
            group = controller.room != null,
        )
        deps.listeners.forEach { listener ->
            scope.launch { listener.onCallEnded(ended) }
        }
    }

    private fun model(controller: CallSessionController, kind: CallNotificationKind): CallNotificationModel {
        val state = controller.state.value
        return CallNotificationModel(
            callId = controller.callIdHex,
            peerName = controller.peer.displayName,
            kind = kind,
            video = state.videoCall,
            connectedAtMillis = state.connectedAtMillis,
            muted = state.micMuted,
            screenSharing = state.screenSharing,
        )
    }

    private fun controller(callId: String): CallSessionController? =
        listOfNotNull(_activeCall.value, waiting).firstOrNull { it.callIdHex == callId }

    // ------------------------------------------------------------------------------------- UI / actions

    fun answer(callId: String, withVideo: Boolean) {
        val call = controller(callId) ?: return
        val room = call.room
        if (room == null) call.answer(withVideo) else scope.launch { joinRoom(call, room, withVideo) }
    }

    private suspend fun joinRoom(invite: CallSessionController, room: CallRoom, withVideo: Boolean) {
        val title = if (room is CallRoom.Group) deps.directory.find(room.groupId)?.title else invite.peer.displayName
        val selfName = selfName()
        if (title == null) {
            invite.decline()
        } else if (invite.state.value.isRinging) {
            // First, so that the call screen finds the group call when the ringing ends.
            deps.groupCalls.join(room, title, selfName, withVideo && invite.state.value.videoCall)
            invite.handOver()
        }
    }

    private suspend fun selfName(): String = deps.peerResolver.displayName(deps.identity.userId)

    /** Brings [userId] into the running call, which moves to a room for it: a 1:1 connection has only two ends. */
    fun addPerson(userId: ByteArray): Job = scope.launch {
        val call = _activeCall.value ?: return@launch
        call.setAddFailed(false)
        val before = call.state.value
        val title = "${call.peer.displayName}, ${deps.peerResolver.displayName(userId)}"
        val selfName = selfName()
        val room = try {
            deps.groupCalls.newRoom(before.videoCall)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "no room to add a person" }
            null
        }
        if (room == null || !call.moveTo(room.link)) {
            call.setAddFailed(true)
            return@launch
        }
        val now = call.state.value
        deps.groupCalls.join(room, title, selfName, video = call.wantsCamera, micOn = !now.micMuted)
        deps.groupCalls.invite(userId)
    }

    /** The peer added someone. */
    private suspend fun follow(call: CallSessionController, link: CallLink) {
        val selfName = selfName()
        val now = call.state.value
        if (now.phase != CallPhase.CONNECTED && now.phase != CallPhase.RECONNECTING) return
        // First, so that the screen and the foreground service pass from one call to the other.
        deps.groupCalls.join(CallRoom.Link(link), call.peer.displayName, selfName, call.wantsCamera, micOn = !now.micMuted)
        call.moved()
    }

    override fun decline(callId: String) {
        controller(callId)?.decline()
    }

    override fun hangUp(callId: String) {
        controller(callId)?.hangUp()
    }

    override fun toggleMute(callId: String) {
        controller(callId)?.toggleMute()
    }

    /** Phase 155: promotes the call service to mediaProjection, then starts presenting. */
    fun startScreenShare(request: ScreenShareRequest): Job = scope.launch {
        val c = _activeCall.value ?: return@launch
        system.showNotification(model(c, CallNotificationKind.ONGOING).copy(screenSharing = true))
        if (!system.awaitScreenCaptureForeground()) {
            SafeLogger.w(TAG) { "mediaProjection foreground service unavailable; not sharing" }
            system.showNotification(model(c, CallNotificationKind.ONGOING))
            c.screenShareRefused()
            return@launch
        }
        c.startScreenShare(request).join()
        // Refused after all: Android shows the user a running capture for as long as the service has its type.
        val state = c.state.value
        if (state.isActive && !state.screenSharing) system.showNotification(model(c, CallNotificationKind.ONGOING))
    }

    fun stopScreenShare() {
        _activeCall.value?.stopScreenShare()
    }

    override fun stopScreenShare(callId: String) {
        controller(callId)?.stopScreenShare()
    }

    fun selectAudioRoute(route: AudioRoute) {
        _activeCall.value?.selectAudioRoute(route)
    }

    // ------------------------------------------------------------------------------------- Telecom

    override fun onAnswer(callId: String, withVideo: Boolean) = answer(callId, withVideo)

    override fun onReject(callId: String) = decline(callId)

    override fun onDisconnect(callId: String) = hangUp(callId)

    override fun onHold(callId: String, held: Boolean) {
        controller(callId)?.setHeld(held)
    }

    override fun onMuteRequested(callId: String, muted: Boolean) {
        val c = controller(callId) ?: return
        if (c.state.value.micMuted != muted) c.setMuted(muted)
    }

    override fun onAudioEndpoint(callId: String, endpoint: TelecomAudioEndpoint) {
        val route = when (endpoint) {
            TelecomAudioEndpoint.EARPIECE -> AudioRoute.EARPIECE
            TelecomAudioEndpoint.SPEAKER -> AudioRoute.SPEAKER
            TelecomAudioEndpoint.WIRED_HEADSET -> AudioRoute.WIRED_HEADSET
            TelecomAudioEndpoint.BLUETOOTH -> AudioRoute.BLUETOOTH
            TelecomAudioEndpoint.STREAMING, TelecomAudioEndpoint.UNKNOWN -> return
        }
        val c = controller(callId) ?: return
        if (c.state.value.audioRoute != route) c.selectAudioRoute(route)
    }

    override fun onShowIncomingCallUi(callId: String) {
        val c = controller(callId) ?: return
        if (c.state.value.phase != CallPhase.RINGING_LOCAL) return
        system.showNotification(model(c, CallNotificationKind.INCOMING))
        system.startRinging()
    }

    override fun onSilence(callId: String) {
        if (controller(callId) != null) system.stopRinging()
    }

    override fun onTelecomFailure(callId: String, incoming: Boolean) {
        if (controller(callId) == null) return
        if (incoming) onShowIncomingCallUi(callId) else SafeLogger.w(TAG) { "telecom refused outgoing call; media continues" }
    }

    private fun ByteArray.hex(): String = toHex()

    companion object {
        private const val TAG = "CallManager"
        private const val KNOWN_CALLS = 64

        /** Parses a hex call id from intents / notifications. */
        fun callIdBytes(callIdHex: String): ByteArray = callIdHex.hexToBytes()
    }
}
