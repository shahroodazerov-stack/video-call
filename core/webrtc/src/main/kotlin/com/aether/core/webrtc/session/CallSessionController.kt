package com.aether.core.webrtc.session

import com.aether.core.common.log.SafeLogger
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.toHex
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.degradation.AudioOnlyReason
import com.aether.core.webrtc.degradation.DegradationMonitor
import com.aether.core.webrtc.degradation.DegradationState
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.CallMediaKeyRing
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.ice.IceCandidateSpec
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.ice.IceRestartController
import com.aether.core.webrtc.ice.TrickleIceBatcher
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.sdp.VoicePlan
import com.aether.core.webrtc.sdp.VoiceTuner
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.util.monotonicMillis
import com.google.protobuf.ByteString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * State machine of one 1:1 call (Phases 149–150): signaling (offer/answer/trickle ICE/ICE restart/hangup), media
 * controls, the Audio-First degradation loop, handover restarts, E2EE key distribution and mid-call voice ↔ video
 * escalation with consent. All mutable state is confined to [CallSessionDeps.dispatcher] (single-threaded).
 */
class CallSessionController(
    val callId: ByteArray,
    val direction: CallDirectionKind,
    val peer: CallPeer,
    initialVideo: Boolean,
    private val deps: CallSessionDeps,
    initialRemoteDevice: Int = 0,
    /** The caller asks into this room; answering joins it ([handOver]) instead of connecting to the caller. */
    val room: CallRoom? = null,
) {
    val callIdHex: String = callId.toHex()
    private val scope = CoroutineScope(SupervisorJob() + deps.dispatcher + CoroutineExceptionHandler { _, e -> onUnexpected(e) })
    private val localParticipantId = participantId(deps.identity.userId, deps.identity.deviceId)

    private val _state = MutableStateFlow(
        CallUiState(
            callId = callIdHex,
            peer = peer,
            direction = direction,
            phase = if (direction == CallDirectionKind.OUTGOING) CallPhase.CALLING else CallPhase.RINGING_LOCAL,
            videoCall = initialVideo,
            localVideoEnabled = initialVideo && direction == CallDirectionKind.OUTGOING,
            remoteVideoActive = false,
        ),
    )
    val state: StateFlow<CallUiState> = _state.asStateFlow()

    private val _appData = MutableSharedFlow<ByteArray>(extraBufferCapacity = APP_DATA_BUFFER)

    /** Non-control data-channel messages (Watch-Together, Phase 159). */
    val appData: SharedFlow<ByteArray> = _appData.asSharedFlow()

    /** Sends an application message (> 2 bytes, own magic byte) over the E2EE data channel. */
    fun sendAppData(bytes: ByteArray): Boolean {
        require(bytes.size > 2) { "app messages must not look like control messages" }
        return session?.sendData(bytes) ?: false
    }

    private val _moves = MutableSharedFlow<CallLink>(extraBufferCapacity = 1)

    /** The peer added someone: the call goes on in this room. */
    val moves: SharedFlow<CallLink> = _moves.asSharedFlow()
    private var moving = false

    private val _videoTracks = MutableStateFlow(CallVideoTracks())
    val videoTracks: StateFlow<CallVideoTracks> = _videoTracks.asStateFlow()

    private var session: PeerSession? = null
    private var remoteDevice: Int = initialRemoteDevice
    private var pendingRemoteOffer: String? = null
    private val pendingCandidates = ArrayList<IceCandidateSpec>()
    private var monitor: DegradationMonitor? = null
    private var iceRestart: IceRestartController? = null
    private var batcher: TrickleIceBatcher? = null
    private val keyRing = CallMediaKeyRing(localParticipantId)
    private var profile: CallNetworkProfile = deps.network.profile.value

    /** What our last offer or answer was made for: it tells the peer how good the voice it sends us may be. */
    private var describedProfile = profile
    private var describeJob: Job? = null
    private val voice = VoiceTuner(profile)
    private var sentVoice: VoicePlan? = null
    private var degradation: DegradationState? = null
    private var makingOffer = false

    /** The camera gives way to a shared screen and comes back after it. */
    private var cameraAfterShare = false

    /** The video we asked the peer for on a voice call is our screen. */
    private var offeredScreen = false

    /** What the peer said of its camera or screen, also before its answer makes this a video call. */
    private var peerSendsVideo = false
    private var shareProblemJob: Job? = null

    /** The connection as last reported, also while the call is on hold and its phase does not show it. */
    private var link = IceLinkState.NEW

    /** An offer of ours is out and unanswered. */
    private var offerPending = false

    /** Sends our ICE restart or re-offer again while it stays unanswered. */
    private var resendJob: Job? = null

    /** The network changed before anyone answered: restart ICE once someone does. */
    private var restartDeferred = false
    private var timeoutJob: Job? = null
    private var reconnectJob: Job? = null

    /** Runs from the answer until the first connection. */
    private var connectJob: Job? = null
    private val qualityAccumulator = CallQualityAccumulator()

    /** Running quality summary of this call (written to the call log when it ends). */
    val quality: CallQualityAccumulator get() = qualityAccumulator

    // ---------------------------------------------------------------------------------------------- lifecycle

    /** Outgoing: opens the media session and sends the offer. */
    fun start() = launch {
        check(direction == CallDirectionKind.OUTGOING) { "start() is for outgoing calls" }
        deps.audioRouting.start()
        collectKeys()
        // Armed first: sending the offer waits for a connection, and a call placed offline must still give up.
        timeoutJob = scope.launch {
            delay(deps.timeouts.noAnswerMs)
            if (isUnanswered()) end(CallEndReason.NO_ANSWER, CallSignal.HangupDetail.Reason.TIMEOUT)
        }
        val s = openSession()
        if (state.value.videoCall) enableCamera(s, true)
        val sdp = makeOffer(s, withVideo = state.value.videoCall)
        send { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp).setVideo(state.value.videoCall)) }
    }

    /** Placed and not yet picked up on any of the callee's devices. */
    private fun isUnanswered(): Boolean = state.value.phase == CallPhase.CALLING || state.value.phase == CallPhase.RINGING_REMOTE

    private suspend fun makeOffer(s: PeerSession, withVideo: Boolean, iceRestart: Boolean = false): String {
        makingOffer = true
        resendJob?.cancel()
        describedProfile = profile
        try {
            return s.createOffer(withVideo = withVideo, iceRestart = iceRestart).also { offerPending = true }
        } finally {
            makingOffer = false
        }
    }

    /** [withVideo] says whether our video may ever flow, not whether the camera is on: turning it on later sends no offer. */
    private suspend fun makeAnswer(s: PeerSession, withVideo: Boolean): String {
        describedProfile = profile
        return s.createAnswer(withVideo)
    }

    /**
     * Installs the media keys of this call from the moment it exists. The caller sends its key together with the offer,
     * long before the callee picks up; a key taken only once the media session is open would never be seen.
     */
    private fun collectKeys() {
        scope.launch {
            deps.keyDistributor.incoming.collect { incoming ->
                if (incoming.envelope.callId.contentEquals(callId)) keyRing.acceptRemote(incoming)
            }
        }
    }

    /** Rings behind another call: set before [ring], cleared by [takeAudio] once that call has ended. */
    var waiting = false

    fun takeAudio() = launch {
        waiting = false
        deps.audioRouting.start()
    }

    /** Incoming: registers the caller's offer, tells the caller we are ringing and arms the ring timeout. */
    fun ring(offer: CallSignal) = launch {
        check(direction == CallDirectionKind.INCOMING) { "ring() is for incoming calls" }
        remoteDevice = offer.fromDevice
        pendingRemoteOffer = offer.offer.sdp
        if (!waiting) deps.audioRouting.start()
        collectKeys()
        send { setRinging(CallSignal.RingingNotice.getDefaultInstance()) }
        timeoutJob = scope.launch {
            delay(deps.timeouts.ringMs)
            if (state.value.phase == CallPhase.RINGING_LOCAL) end(CallEndReason.MISSED)
        }
    }

    fun answer(withVideo: Boolean) = launch {
        if (state.value.phase != CallPhase.RINGING_LOCAL) return@launch
        val offer = pendingRemoteOffer ?: return@launch
        timeoutJob?.cancel()
        val video = withVideo && state.value.videoCall
        _state.update { it.copy(phase = CallPhase.CONNECTING, videoCall = video, localVideoEnabled = video) }
        val s = openSession()
        s.setRemoteOffer(offer)
        pendingRemoteOffer = null
        if (video) enableCamera(s, true)
        val sdp = makeAnswer(s, withVideo = video)
        awaitConnection()
        send { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }
        deps.audioRouting.activate()
    }

    fun decline() = launch {
        if (state.value.phase != CallPhase.RINGING_LOCAL) return@launch
        end(CallEndReason.DECLINED, CallSignal.HangupDetail.Reason.DECLINED)
    }

    fun hangUp() = launch {
        if (!state.value.isActive) return@launch
        when (state.value.phase) {
            CallPhase.CALLING, CallPhase.RINGING_REMOTE -> end(CallEndReason.CANCELLED, CallSignal.HangupDetail.Reason.NORMAL)
            CallPhase.RINGING_LOCAL -> end(CallEndReason.DECLINED, CallSignal.HangupDetail.Reason.DECLINED)
            else -> end(CallEndReason.HANGUP_LOCAL, CallSignal.HangupDetail.Reason.NORMAL)
        }
    }

    /** Answered by joining the call room: the empty answer stops this account's other devices from ringing. */
    fun handOver() = launch {
        if (state.value.phase != CallPhase.RINGING_LOCAL) return@launch
        sendDetached(remoteDevice) { setAnswer(CallSignal.SdpAnswer.getDefaultInstance()) }
        end(CallEndReason.MOVED)
    }

    /**
     * Takes the peer along into [link] and ends this call; false when the peer could not be told and the call goes on.
     * The peer hangs up once it is on its way, so the message has arrived by then.
     */
    suspend fun moveTo(link: CallLink): Boolean = withContext(deps.dispatcher) {
        val connected = state.value.phase == CallPhase.CONNECTED
        if (!connected || session?.sendData(CallControlMessage.MoveTo(link).encode()) != true) return@withContext false
        moving = true
        withTimeoutOrNull(MOVE_TIMEOUT_MS) { state.first { !it.isActive } }
        end(CallEndReason.MOVED, CallSignal.HangupDetail.Reason.NORMAL)
        true
    }

    /** The other half of the peer's [moveTo]. */
    fun moved() = launch { end(CallEndReason.MOVED, CallSignal.HangupDetail.Reason.NORMAL) }

    /** The person to add could not be: shown until the next try. */
    fun setAddFailed(failed: Boolean) = launch { _state.update { it.copy(addFailed = failed) } }

    /** Busy elsewhere (another call active): reject without ringing. */
    fun rejectBusy(offer: CallSignal) = launch {
        remoteDevice = offer.fromDevice
        end(CallEndReason.MISSED, CallSignal.HangupDetail.Reason.BUSY)
    }

    /** Telecom/platform failure: end without signaling more than a FAILED hangup. */
    fun fail() = launch { end(CallEndReason.FAILED, CallSignal.HangupDetail.Reason.FAILED) }

    /** A failure nothing else handles must not take the app down; before media flows it also ends the call. */
    private fun onUnexpected(error: Throwable) {
        SafeLogger.e(TAG, error) { "call operation failed" }
        when (state.value.phase) {
            CallPhase.CONNECTED, CallPhase.RECONNECTING, CallPhase.ON_HOLD, CallPhase.ENDED -> Unit
            else -> fail()
        }
    }

    // ---------------------------------------------------------------------------------------------- controls

    fun setMuted(muted: Boolean) = launch { setMutedNow(muted) }

    fun toggleMute() = launch { setMutedNow(!state.value.micMuted) }

    private fun setMutedNow(muted: Boolean) {
        // Unmuting a call on hold takes effect when it resumes.
        session?.setMicrophoneEnabled(!muted && state.value.phase != CallPhase.ON_HOLD)
        _state.update { it.copy(micMuted = muted) }
        session?.sendData(CallControlMessage.Muted(muted).encode())
    }

    fun selectAudioRoute(route: AudioRoute) = launch { deps.audioRouting.select(route) }

    /** The user's camera is on, or will be once the shared screen that took its place ends. */
    val wantsCamera: Boolean get() = state.value.localVideoEnabled || cameraAfterShare

    fun flipCamera() = launch {
        val s = session ?: return@launch
        if (!state.value.localVideoEnabled) return@launch
        if (s.switchCamera()) {
            _state.update { it.copy(cameraFacing = it.cameraFacing.flipped()) }
        }
    }

    /**
     * Camera on/off. On a video call this just toggles the camera; on a voice call turning it on starts the
     * consented escalation of Phase 150 ([requestVideoUpgrade]).
     */
    fun setVideoEnabled(enabled: Boolean) = launch {
        val s = session ?: return@launch
        val current = state.value
        when {
            // One video at a time: asking for the camera ends the presentation.
            enabled && current.screenSharing -> {
                cameraAfterShare = true
                stopScreenShareNow()
            }
            enabled && !current.videoCall -> requestVideoUpgradeNow(s)
            current.videoCall -> {
                enableCamera(s, enabled)
                if (!enabled && !current.remoteVideoActive) downgradeToVoiceNow(s)
            }
        }
    }

    fun setAudioOnlySaver(enabled: Boolean) = launch {
        _state.update { it.copy(audioOnlySaver = enabled) }
        monitor?.setUserSaver(enabled)
    }

    /** GSM call-waiting hold from Telecom: silence both directions until resumed. A call nobody answered yet just rings on. */
    fun setHeld(held: Boolean) = launch {
        val s = session ?: return@launch
        if (isUnanswered() || held == (state.value.phase == CallPhase.ON_HOLD)) return@launch
        s.setMicrophoneEnabled(!held && !state.value.micMuted)
        s.setPlaybackEnabled(!held)
        applyVideoSending(s, held)
        s.sendData(CallControlMessage.Held(held).encode())
        if (held) {
            connectJob?.cancel()
            _state.update { it.copy(phase = CallPhase.ON_HOLD) }
        } else {
            _state.update { it.copy(phase = if (it.connectedAtMillis == null) CallPhase.CONNECTING else CallPhase.CONNECTED) }
            if (state.value.phase == CallPhase.CONNECTING) awaitConnection()
            // The connection may have been made or lost meanwhile.
            onIceState(link)
        }
    }

    /**
     * Whether our camera or screen goes out now. On a link too weak for video the camera stops, but a shared screen goes
     * on as a slideshow: most of the time it stands still and costs next to nothing.
     */
    private fun applyVideoSending(s: PeerSession, held: Boolean = state.value.phase == CallPhase.ON_HOLD) {
        val current = state.value
        val link = degradation
        val carriesVideo = link?.videoAllowed ?: true
        val slideshow = current.screenSharing && !carriesVideo && link?.reason == AudioOnlyReason.WEAK_SIGNAL
        val wanted = current.screenSharing || current.localVideoEnabled
        s.setVideoSendAllowed(!held && wanted && (carriesVideo || slideshow), slideshow)
    }

    // ---------------------------------------------------------------------------------------------- Phase 155

    /**
     * Presents the screen instead of the camera. On a voice call this also offers video to the peer (who sees the
     * usual consent prompt). Call through [CallManager.startScreenShare], which first moves the foreground service to
     * the mediaProjection type.
     */
    fun startScreenShare(request: ScreenShareRequest) = launch {
        val s = session ?: return@launch
        val before = state.value
        if (before.phase != CallPhase.CONNECTED && before.phase != CallPhase.RECONNECTING || before.screenSharing) return@launch
        reportShareProblem(null)
        if (!profile.allowsVideo) {
            reportShareProblem(ScreenShareProblem.WEAK_NETWORK)
            return@launch
        }
        val started = s.startScreenShare(request) { scope.launch { stopScreenShareNow() } }
        if (!started) {
            reportShareProblem(ScreenShareProblem.REFUSED)
            return@launch
        }
        cameraAfterShare = before.localVideoEnabled
        _state.update { it.copy(screenSharing = true, localVideoEnabled = false) }
        applyVideoSending(s)
        // Before the offer below, so that the peer is asked about a screen and not about cameras.
        s.sendData(CallControlMessage.Presenting(true).encode())
        s.sendData(CallControlMessage.CameraOn(true).encode())
        if (!state.value.videoCall && !state.value.outgoingVideoRequestPending) {
            offeredScreen = true
            _state.update { it.copy(outgoingVideoRequestPending = true, videoRequestDeclined = false) }
            renegotiate(s, withVideo = true)
        }
    }

    /** The system would not let the screen be captured: said, so that the button does not seem to do nothing. */
    fun screenShareRefused() = launch { reportShareProblem(ScreenShareProblem.REFUSED) }

    fun stopScreenShare() = launch { stopScreenShareNow() }

    private suspend fun stopScreenShareNow() {
        val s = session ?: return
        if (!state.value.screenSharing) return
        s.stopScreenShare()
        _state.update { it.copy(screenSharing = false) }
        s.sendData(CallControlMessage.Presenting(false).encode())
        if (cameraAfterShare) {
            cameraAfterShare = false
            enableCamera(s, true)
        } else {
            applyVideoSending(s)
            s.sendData(CallControlMessage.CameraOn(false).encode())
            endUnusedVideo(s)
        }
    }

    /** A call without any camera or screen left is a voice call again, as when the last camera is switched off. */
    private suspend fun endUnusedVideo(s: PeerSession) {
        val now = state.value
        if (now.videoCall && !now.localVideoEnabled && !now.screenSharing && !now.remoteVideoActive) downgradeToVoiceNow(s)
    }

    private fun reportShareProblem(problem: ScreenShareProblem?) {
        shareProblemJob?.cancel()
        _state.update { it.copy(screenShareProblem = problem) }
        if (problem == null) return
        shareProblemJob = scope.launch {
            delay(SHARE_PROBLEM_MS)
            _state.update { it.copy(screenShareProblem = null) }
        }
    }

    /** The peer's answer to our screen on a voice call. A viewer's own camera stays off, so its answer says nothing of it. */
    private suspend fun onScreenAnswered(s: PeerSession, accepted: Boolean) {
        offeredScreen = false
        _state.update { it.copy(outgoingVideoRequestPending = false, videoCall = true, remoteVideoActive = accepted && peerSendsVideo) }
        if (!accepted && state.value.screenSharing) {
            stopScreenShareNow()
            reportShareProblem(ScreenShareProblem.DECLINED)
        } else {
            // Stopped before the peer answered.
            endUnusedVideo(s)
        }
    }

    // ---------------------------------------------------------------------------------------------- Phase 150

    /** Accepts the peer's request to turn on video (consent prompt → "Accept"). */
    fun acceptVideoUpgrade() = launch {
        val s = session ?: return@launch
        val offer = pendingRemoteOffer ?: return@launch
        if (state.value.incomingVideoRequest == null) return@launch
        pendingRemoteOffer = null
        s.setRemoteOffer(offer)
        // Looking at the peer's screen takes no camera of ours; the button turns it on later.
        val screen = state.value.remoteScreenSharing
        if (!screen) enableCamera(s, true)
        val sdp = makeAnswer(s, withVideo = true)
        send { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }
        // What the peer said of its video before this was a video call counts now.
        _state.update { it.copy(incomingVideoRequest = null, videoCall = true, remoteVideoActive = peerSendsVideo) }
    }

    /** Declines the escalation ("Audio Only"): answers without sending our video; the peer may still show theirs. */
    fun declineVideoUpgrade() = launch {
        val s = session ?: return@launch
        val offer = pendingRemoteOffer ?: return@launch
        if (state.value.incomingVideoRequest == null) return@launch
        pendingRemoteOffer = null
        s.setRemoteOffer(offer)
        val sdp = makeAnswer(s, withVideo = false)
        send { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }
        _state.update { it.copy(incomingVideoRequest = null) }
    }

    fun requestVideoUpgrade() = launch { session?.let { requestVideoUpgradeNow(it) } }

    fun downgradeToVoice() = launch { session?.let { downgradeToVoiceNow(it) } }

    private suspend fun requestVideoUpgradeNow(s: PeerSession) {
        if (!profile.allowsVideo || state.value.outgoingVideoRequestPending) return
        if (!enableCamera(s, true)) return
        _state.update { it.copy(outgoingVideoRequestPending = true, videoRequestDeclined = false) }
        renegotiate(s, withVideo = true)
    }

    private suspend fun downgradeToVoiceNow(s: PeerSession) {
        enableCamera(s, false)
        _state.update { it.copy(videoCall = false, localVideoEnabled = false, remoteVideoActive = false) }
        renegotiate(s, withVideo = false)
    }

    private suspend fun renegotiate(s: PeerSession, withVideo: Boolean) {
        val sdp = makeOffer(s, withVideo)
        send { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp).setVideo(withVideo)) }
    }

    // ---------------------------------------------------------------------------------------------- signals

    fun onSignal(signal: CallSignal) = launch {
        SafeLogger.d(TAG) { "rx signal=${signal.payloadCase} phase=${state.value.phase}" }
        when (signal.payloadCase) {
            CallSignal.PayloadCase.OFFER -> onRemoteOffer(signal)
            CallSignal.PayloadCase.ANSWER -> onRemoteAnswer(signal)
            CallSignal.PayloadCase.ICE -> signal.ice.candidatesList.forEach {
                addCandidate(IceCandidateSpec(it.candidate, it.sdpMid.ifEmpty { null }, it.sdpMlineIndex))
            }
            CallSignal.PayloadCase.ICE_RESTART -> onRemoteIceRestart(signal.iceRestart.sdp)
            CallSignal.PayloadCase.HANGUP -> {
                // Another device of this account declined: it only concerns a device that is still ringing.
                val own = signal.fromUser.toByteArray().contentEquals(deps.identity.userId)
                if (!own || state.value.phase == CallPhase.RINGING_LOCAL) onRemoteHangup(signal.hangup.reason)
            }
            CallSignal.PayloadCase.RINGING -> if (state.value.phase == CallPhase.CALLING) {
                // Several devices may ring; signals keep going to all of them until one answers.
                _state.update { it.copy(phase = CallPhase.RINGING_REMOTE) }
            }
            else -> Unit
        }
    }

    private suspend fun onRemoteOffer(signal: CallSignal) {
        val s = session
        if (s == null) {
            // Duplicate initial offer while ringing: keep the latest.
            if (state.value.phase == CallPhase.RINGING_LOCAL) pendingRemoteOffer = signal.offer.sdp
            return
        }
        if (losesGlare()) return
        val wantsVideo = signal.offer.video
        val current = state.value
        if (wantsVideo && !current.videoCall) {
            // Phase 150: escalation needs explicit consent before we answer.
            pendingRemoteOffer = signal.offer.sdp
            _state.update { it.copy(incomingVideoRequest = VideoUpgradeRequest(peer.displayName)) }
            return
        }
        s.setRemoteOffer(signal.offer.sdp)
        if (!wantsVideo && current.incomingVideoRequest != null) {
            // Taken back before we answered it.
            pendingRemoteOffer = null
            _state.update { it.copy(incomingVideoRequest = null) }
        }
        if (!wantsVideo && current.videoCall) {
            enableCamera(s, false)
            _state.update { it.copy(videoCall = false, localVideoEnabled = false, remoteVideoActive = false) }
            // Ours started just as the peer, seeing no video, went back to voice.
            cameraAfterShare = false
            stopScreenShareNow()
        }
        val sdp = makeAnswer(s, withVideo = state.value.videoCall)
        send { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }
    }

    /**
     * Perfect negotiation: when both sides offered at once, the impolite caller ignores the callee's offer (true here)
     * and the polite callee rolls its own back, which applying the remote offer does.
     */
    private fun losesGlare(): Boolean {
        if (!makingOffer && !offerPending) return false
        if (direction == CallDirectionKind.OUTGOING) return true
        offerPending = false
        offeredScreen = false
        _state.update { it.copy(outgoingVideoRequestPending = false) }
        return false
    }

    private suspend fun onRemoteAnswer(signal: CallSignal) {
        val s = session ?: return
        // A second device that picked up too late, or an answer to an offer that was rolled back.
        if (!offerPending) return
        offerPending = false
        val current = state.value
        if (isUnanswered()) {
            remoteDevice = signal.fromDevice
            s.bindParticipant(participantId(peer.userId, remoteDevice))
        }
        s.setRemoteAnswer(signal.answer.sdp)
        when {
            current.phase == CallPhase.CALLING || current.phase == CallPhase.RINGING_REMOTE -> {
                timeoutJob?.cancel()
                _state.update { it.copy(phase = CallPhase.CONNECTING) }
                awaitConnection()
                deps.audioRouting.activate()
                if (restartDeferred) {
                    restartDeferred = false
                    scope.launch { restartIce() }
                }
            }
            offeredScreen -> onScreenAnswered(s, accepted = s.remoteOffersVideo(signal.answer.sdp))
            current.outgoingVideoRequestPending -> {
                val accepted = s.remoteOffersVideo(signal.answer.sdp)
                _state.update {
                    it.copy(
                        outgoingVideoRequestPending = false,
                        videoCall = true,
                        remoteVideoActive = accepted,
                        videoRequestDeclined = !accepted,
                    )
                }
            }
        }
        describeProfile()
    }

    private suspend fun onRemoteIceRestart(sdp: String) {
        val s = session ?: return
        if (losesGlare()) return
        s.setRemoteOffer(sdp)
        val answer = makeAnswer(s, withVideo = state.value.videoCall)
        send { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(answer)) }
    }

    private fun onRemoteHangup(reason: CallSignal.HangupDetail.Reason) {
        val phase = state.value.phase
        val endReason = when (reason) {
            CallSignal.HangupDetail.Reason.BUSY -> CallEndReason.BUSY
            CallSignal.HangupDetail.Reason.DECLINED -> CallEndReason.DECLINED
            CallSignal.HangupDetail.Reason.TIMEOUT ->
                if (phase == CallPhase.RINGING_LOCAL) CallEndReason.MISSED else CallEndReason.NO_ANSWER
            CallSignal.HangupDetail.Reason.FAILED -> CallEndReason.FAILED
            CallSignal.HangupDetail.Reason.ANSWERED_ELSEWHERE -> {
                // Only devices that are still ringing stop; the device that answered keeps its call.
                if (phase != CallPhase.RINGING_LOCAL) return
                CallEndReason.ANSWERED_ELSEWHERE
            }
            else -> when {
                phase == CallPhase.RINGING_LOCAL -> CallEndReason.MISSED
                moving -> CallEndReason.MOVED
                else -> CallEndReason.HANGUP_REMOTE
            }
        }
        end(endReason)
    }

    private fun addCandidate(candidate: IceCandidateSpec) {
        val s = session
        if (s == null) pendingCandidates += candidate else s.addRemoteCandidate(candidate)
    }

    // ---------------------------------------------------------------------------------------------- media

    private suspend fun openSession(): PeerSession {
        session?.let { return it }
        val servers = deps.iceServers(callId)
        val remoteId = participantId(peer.userId, remoteDevice)
        val s = deps.peerSessionFactory.create(
            PeerSessionConfig(
                iceServers = servers,
                profile = profile,
                polite = direction == CallDirectionKind.INCOMING,
                localParticipantId = localParticipantId,
                remoteParticipantId = remoteId,
                keyRing = keyRing,
                relayOnly = deps.relayOnly(),
            ),
        )
        session = s
        pendingCandidates.forEach(s::addRemoteCandidate)
        pendingCandidates.clear()
        tuneVoice(s)
        // Muted while dialling or answering, before there was a microphone to switch off.
        if (state.value.micMuted) s.setMicrophoneEnabled(false)
        wireSession(s)
        distributeKey()
        return s
    }

    private fun wireSession(s: PeerSession) {
        val window = if (profile == CallNetworkProfile.SURVIVAL_2G) {
            TrickleIceBatcher.WINDOW_2G_MS
        } else {
            TrickleIceBatcher.WINDOW_DEFAULT_MS
        }
        val trickle = TrickleIceBatcher(scope, window) { batch -> sendCandidates(batch) }
        batcher = trickle
        val restart = IceRestartController(scope, nowMillis = { deps.clock.monotonicMillis() }, restartIce = { restartIce() })
        iceRestart = restart
        restart.observe(deps.network.handovers)
        scope.launch {
            restart.lastBlip.collect { blip -> if (blip != null) _state.update { it.copy(lastHandoverBlipMs = blip.blipMs) } }
        }
        // Listens before this returns: the session keeps no event for later, and an offer made right after this can report
        // our candidates before a queued coroutine has started. Without them the peer may have no way to reach us.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { s.events.collect { onPeerEvent(it, trickle, restart) } }
        scope.launch { s.videoTracks.collect { tracks -> _videoTracks.value = tracks } }
        val degradationMonitor = DegradationMonitor(source = { s.stats() }, clock = deps.clock)
        monitor = degradationMonitor
        degradationMonitor.setProfile(profile)
        if (state.value.audioOnlySaver) degradationMonitor.setUserSaver(true)
        degradationMonitor.start(scope)
        scope.launch { degradationMonitor.state.collect(::onDegradation) }
        scope.launch {
            degradationMonitor.metrics.collect { metrics ->
                val sample = degradationMonitor.latestSample.value
                if (metrics != null && sample != null) onMetrics(sample, metrics)
            }
        }
        scope.launch {
            deps.network.profile.collect { newProfile ->
                if (newProfile == profile) return@collect
                profile = newProfile
                voice.onProfile(newProfile)
                s.applyNetworkProfile(newProfile)
                tuneVoice(s)
                degradationMonitor.setProfile(newProfile)
                // The camera may have been asked for while the network was too slow to start it.
                if (newProfile.allowsVideo && state.value.localVideoEnabled) enableCamera(s, true)
                describeProfile()
            }
        }
        scope.launch { deps.audioRouting.state.collect(::onAudioRoutes) }
        followVideoUpgrades()
    }

    private fun onPeerEvent(event: PeerEvent, trickle: TrickleIceBatcher, restart: IceRestartController) {
        when (event) {
            is PeerEvent.LocalCandidate -> trickle.add(event.candidate)
            is PeerEvent.IceState -> {
                restart.onIceState(event.state)
                onIceState(event.state)
            }
            is PeerEvent.DataReceived -> when (val msg = CallControlMessage.decode(event.bytes)) {
                is CallControlMessage.Muted -> _state.update { it.copy(remoteMuted = msg.muted) }
                is CallControlMessage.CameraOn -> {
                    peerSendsVideo = msg.on
                    _state.update { it.copy(remoteVideoActive = msg.on && it.videoCall) }
                    // It gave up before we answered: nothing is left to ask our user.
                    if (!msg.on && state.value.incomingVideoRequest != null) declineVideoUpgrade()
                }
                is CallControlMessage.Presenting -> _state.update { it.copy(remoteScreenSharing = msg.on) }
                // When both add someone at once, both sides must pick the same room.
                is CallControlMessage.MoveTo -> {
                    val keepsOwnRoom = moving && deps.identity.userId.toHex() < peer.userId.toHex()
                    if (!keepsOwnRoom) _moves.tryEmit(msg.link)
                }
                is CallControlMessage.Held -> _state.update { it.copy(remoteOnHold = msg.held) }
                null -> _appData.tryEmit(event.bytes)
            }
            PeerEvent.DataChannelOpen -> {
                session?.sendData(CallControlMessage.Muted(state.value.micMuted).encode())
                val now = state.value
                if (now.screenSharing) session?.sendData(CallControlMessage.Presenting(true).encode())
                session?.sendData(CallControlMessage.CameraOn(now.localVideoEnabled || now.screenSharing).encode())
            }
        }
    }

    private fun onIceState(ice: IceLinkState) {
        link = ice
        val phase = state.value.phase
        SafeLogger.d(TAG) { "ice state=$ice phase=$phase" }
        if (phase == CallPhase.ENDED) return
        when (ice) {
            IceLinkState.CONNECTED -> {
                connectJob?.cancel()
                reconnectJob?.cancel()
                if (phase == CallPhase.CONNECTING || phase == CallPhase.RECONNECTING) {
                    _state.update {
                        it.copy(
                            phase = CallPhase.CONNECTED,
                            connectedAtMillis = it.connectedAtMillis ?: deps.clock.nowMillis(),
                            // Assumed until the peer says otherwise; a reconnect keeps what it said.
                            remoteVideoActive = if (it.connectedAtMillis == null) it.videoCall else it.remoteVideoActive,
                        )
                    }
                }
                describeProfile()
            }
            IceLinkState.DISCONNECTED, IceLinkState.FAILED -> onIceLost(phase)
            else -> Unit
        }
    }

    /**
     * An answered call whose candidates got lost on the way reports neither a connection nor a failure and would say
     * "connecting" for good. The caller, whose offer wins when both make one, starts over; in the end the call gives up.
     */
    private fun awaitConnection() {
        connectJob?.cancel()
        if (link == IceLinkState.CONNECTED) return
        connectJob = scope.launch {
            launch {
                while (true) {
                    delay(CONNECT_AGAIN_MS)
                    deps.network.onCallLinkLost()
                    if (direction == CallDirectionKind.OUTGOING && !offerPending && !makingOffer) restartIce()
                }
            }
            delay(deps.timeouts.connectMs)
            end(CallEndReason.FAILED, CallSignal.HangupDetail.Reason.FAILED)
        }
    }

    private fun onIceLost(phase: CallPhase) {
        if (phase != CallPhase.CONNECTED && phase != CallPhase.CONNECTING) return
        if (phase == CallPhase.CONNECTED) _state.update { it.copy(phase = CallPhase.RECONNECTING) }
        if (reconnectJob?.isActive == true) return
        connectJob?.cancel()
        deps.network.onCallLinkLost()
        reconnectJob = scope.launch {
            // A call that people have talked in stays open until one of them hangs up, however long the network is gone.
            if (state.value.connectedAtMillis == null) {
                launch {
                    delay(deps.timeouts.connectMs)
                    end(CallEndReason.FAILED, CallSignal.HangupDetail.Reason.FAILED)
                }
            }
            // One restart is not enough on a bad network: the next network change or a lost answer can undo it.
            var wait = RESTART_AGAIN_MS
            var unanswered = 0
            while (true) {
                delay(wait)
                wait = (wait * 2).coerceAtMost(RESTART_AGAIN_MAX_MS)
                deps.network.onCallLinkLost()
                if (makingOffer) continue
                // An offer made before a long outage names addresses that are gone by now: it is not waited for forever.
                unanswered = if (offerPending) unanswered + 1 else 0
                if (unanswered < STALE_OFFER_TRIES) {
                    if (offerPending) continue
                } else {
                    unanswered = 0
                }
                restartIce()
            }
        }
    }

    private fun onDegradation(degraded: DegradationState) {
        degradation = degraded
        val s = session ?: return
        applyVideoSending(s)
        voice.onProtect(degraded.protectAudio)
        tuneVoice(s)
        _state.update {
            it.copy(networkPill = if (it.videoCall) degraded.pill else null, videoPausedByNetwork = it.videoCall && !degraded.videoAllowed)
        }
    }

    /** On its own: retuning waits for a negotiation that is under way, which must not hold up the metrics. */
    private fun tuneVoice(s: PeerSession) {
        val plan = voice.plan
        if (plan == sentVoice) return
        sentVoice = plan
        SafeLogger.i(TAG) { "voice ${plan.level} red=${plan.red}" }
        scope.launch { s.applyVoice(plan) }
    }

    private fun onMetrics(sample: CallStatsSample, metrics: LinkMetrics) {
        val telemetry = SignalQuality.telemetry(sample, metrics)
        qualityAccumulator.add(sample, metrics)
        telemetry.roundTripTimeMs?.let { deps.network.onCallRtt(it.toLong()) }
        session?.takeIf { link == IceLinkState.CONNECTED }?.let { s ->
            val showsPicture = state.value.videoCall && state.value.localVideoEnabled && degradation?.videoAllowed != false
            voice.onMetrics(metrics, videoBps = if (showsPicture) SMALLEST_VIDEO_BPS else 0)
            tuneVoice(s)
            metrics.effectiveUplinkBps?.let(s::onUplink)
        }
        _state.update { it.copy(telemetry = telemetry) }
    }

    private fun onAudioRoutes(routes: com.aether.core.webrtc.audio.AudioRouteState) {
        val before = state.value
        _state.update {
            it.copy(audioRoute = routes.selected, availableAudioRoutes = routes.available, audioRouteName = routes.selectedName)
        }
        if (before.availableAudioRoutes.isEmpty() && routes.available.isNotEmpty()) {
            deps.audioRouting.preferredRoute(before.videoCall, routes.available)?.let(deps.audioRouting::select)
        } else {
            // A headset connected during the call takes the sound, also from a speaker chosen earlier.
            val added = routes.available - before.availableAudioRoutes.toSet()
            added.firstOrNull { it in HEADSETS }?.let(deps.audioRouting::select)
            // Unplugging the headset of a video call must not drop the sound to the earpiece of a phone held in front.
            val lost = before.audioRoute
            if (before.videoCall && lost in HEADSETS && lost !in routes.available && routes.available.none { it in HEADSETS }) {
                if (AudioRoute.SPEAKER in routes.available) deps.audioRouting.select(AudioRoute.SPEAKER)
            }
        }
    }

    /** A voice call that became a video call is no longer held to the ear. */
    private fun followVideoUpgrades() = scope.launch {
        state.map { it.videoCall }.distinctUntilChanged().drop(1).filter { it }.collect {
            val routes = deps.audioRouting.state.value
            if (routes.selected == AudioRoute.EARPIECE && AudioRoute.SPEAKER in routes.available) {
                deps.audioRouting.select(AudioRoute.SPEAKER)
            }
        }
    }

    /** On a network too slow for video the camera counts as on, shown as paused, and starts once the network allows it. */
    private suspend fun enableCamera(s: PeerSession, enabled: Boolean): Boolean {
        val ok = s.setCameraEnabled(enabled && profile.allowsVideo)
        val on = enabled && ok
        _state.update { it.copy(localVideoEnabled = on) }
        applyVideoSending(s)
        s.sendData(CallControlMessage.CameraOn(on || state.value.screenSharing).encode())
        return on
    }

    /**
     * Tells the peer about a changed network, or a call set up on 2G would keep its telephone-grade voice for good.
     * Waits a moment because changing networks also restarts ICE, and that offer says the same.
     */
    private fun describeProfile() {
        describeJob?.cancel()
        if (profile == describedProfile || profile == CallNetworkProfile.OFFLINE) return
        describeJob = scope.launch {
            delay(DESCRIBE_DELAY_MS)
            val current = state.value
            if (current.phase != CallPhase.CONNECTED || current.incomingVideoRequest != null || makingOffer || offerPending) return@launch
            // On its own: cancelling this job must not lose an offer that is already on its way.
            if (profile != describedProfile) scope.launch { sendReoffer(iceRestart = false) }
        }
    }

    private suspend fun restartIce() {
        // The callee still has our first offer; a new one now would not match the answer to it.
        if (isUnanswered()) {
            restartDeferred = true
            return
        }
        // Usually at hand; when the broker is slow they are for the next restart, and this one does not wait for them.
        val refresh = scope.launch { refreshIceServers() }
        withTimeoutOrNull(ICE_SERVERS_MS) { refresh.join() }
        sendReoffer(iceRestart = true)
    }

    /** A call can outlive its relay credentials, or have begun on a link too slow to get any. */
    private suspend fun refreshIceServers() {
        val servers = deps.iceServers(callId)
        if (servers.any { it.password != null }) session?.updateIceServers(servers)
    }

    /** An offer the peer answers without asking its user anything, unlike [renegotiate]. */
    private suspend fun sendReoffer(iceRestart: Boolean) {
        val s = session ?: return
        if (state.value.phase == CallPhase.ENDED) return
        val sdp = makeOffer(s, withVideo = state.value.videoCall, iceRestart = iceRestart)
        val offer: CallSignal.Builder.() -> Unit = { setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSdp(sdp)) }
        // Started before the send, which waits while we are offline. A signal written to a dying connection is lost
        // without an error, and an offer left unanswered would also make the caller ignore every offer of the callee.
        // The same offer again is harmless: the peer just answers it again.
        resendJob = scope.launch {
            var wait = RESEND_OFFER_MS
            while (true) {
                delay(wait)
                if (!offerPending) break
                send(payload = offer)
                wait = (wait * 2).coerceAtMost(RESEND_OFFER_MAX_MS)
            }
        }
        send(payload = offer)
    }

    private suspend fun distributeKey() {
        val key = keyRing.rotateLocal()
        try {
            val recipients = listOf(participantId(peer.userId, remoteDevice))
            deps.keyDistributor.send(callId, recipients, CallKeyEnvelope(callId, key.keyIndex, key.material))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "call key distribution failed" }
        }
    }

    // ---------------------------------------------------------------------------------------------- plumbing

    private suspend fun sendCandidates(batch: List<IceCandidateSpec>) {
        val ice = CallSignal.IceCandidates.newBuilder()
        batch.forEach {
            ice.addCandidates(
                CallSignal.IceCandidate.newBuilder()
                    .setCandidate(it.candidate)
                    .setSdpMid(it.sdpMid.orEmpty())
                    .setSdpMlineIndex(it.sdpMLineIndex),
            )
        }
        send { setIce(ice) }
    }

    /**
     * Sent outside the call's own scope, which ends with the call: the microphone and camera must not stay on while a
     * hangup waits for the network. Device 0 is every device of the peer.
     */
    private fun sendDetached(toDevice: Int, payload: CallSignal.Builder.() -> Unit) {
        CoroutineScope(deps.dispatcher).launch { withTimeoutOrNull(HANGUP_SEND_MS) { send(toDevice, payload) } }
    }

    private suspend fun send(toDevice: Int = remoteDevice, payload: CallSignal.Builder.() -> Unit) {
        val signal = CallSignal.newBuilder()
            .setCallId(ByteString.copyFrom(callId))
            .setFromUser(ByteString.copyFrom(deps.identity.userId))
            .setFromDevice(deps.identity.deviceId)
            .setToUser(ByteString.copyFrom(peer.userId))
            .setToDevice(toDevice)
            .apply(payload)
            .build()
        try {
            deps.transport.send(signal)
            SafeLogger.d(TAG) { "tx signal=${signal.payloadCase}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "signal ${signal.payloadCase} not sent" }
        }
    }

    /** Ends the call and releases the microphone, camera and connection at once, then tells the peer ([hangup]). */
    private fun end(reason: CallEndReason, hangup: CallSignal.HangupDetail.Reason? = null) {
        if (state.value.phase == CallPhase.ENDED) return
        // Until someone answers, every device of the callee may be ringing or about to be woken.
        if (hangup != null) {
            sendDetached(if (isUnanswered()) 0 else remoteDevice) {
                setHangup(CallSignal.HangupDetail.newBuilder().setReason(hangup))
            }
        }
        timeoutJob?.cancel()
        reconnectJob?.cancel()
        connectJob?.cancel()
        iceRestart?.cancel()
        monitor?.stop()
        session?.close()
        session = null
        keyRing.clear()
        // A waiting call never took the audio; it is still the running call's.
        if (!waiting) deps.audioRouting.stop()
        _videoTracks.value = CallVideoTracks()
        _state.update { it.copy(phase = CallPhase.ENDED, endReason = reason, incomingVideoRequest = null) }
        SafeLogger.i(TAG) { "call ended: $reason" }
        scope.cancel()
    }

    private fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    companion object {
        private const val TAG = "CallSession"
        private val HEADSETS = setOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED_HEADSET)
        private const val APP_DATA_BUFFER = 32

        /** The smallest picture with its headers. */
        private const val SMALLEST_VIDEO_BPS = 28_000L
        private const val DESCRIBE_DELAY_MS = 2_000L
        private const val RESEND_OFFER_MS = 4_000L
        private const val RESEND_OFFER_MAX_MS = 16_000L
        private const val RESTART_AGAIN_MS = 8_000L
        private const val RESTART_AGAIN_MAX_MS = 15_000L
        private const val STALE_OFFER_TRIES = 3
        private const val ICE_SERVERS_MS = 300L

        /** Longer than a first connection takes on 2G, where starting over too early would only delay it. */
        private const val CONNECT_AGAIN_MS = 15_000L
        private const val MOVE_TIMEOUT_MS = 3_000L
        private const val HANGUP_SEND_MS = 30_000L
        private const val SHARE_PROBLEM_MS = 6_000L

        fun participantId(userId: ByteArray, deviceId: Int): String = "${userId.toHex()}:$deviceId"
    }
}
