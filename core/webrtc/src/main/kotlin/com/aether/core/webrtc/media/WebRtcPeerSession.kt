package com.aether.core.webrtc.media

import android.content.Context
import com.aether.core.common.log.SafeLogger
import com.aether.core.webrtc.audio.ns.NoiseSuppressionController
import com.aether.core.webrtc.e2ee.AetherFrameKeyProvider
import com.aether.core.webrtc.e2ee.PeerFrameCryptors
import com.aether.core.webrtc.engine.AudioProcessingConfig
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.ice.IceCandidateSpec
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.ice.IceServerSpec
import com.aether.core.webrtc.ice.RtcConfigurationFactory
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.screenshare.CallScreenCapturer
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.sdp.SdpInspector
import com.aether.core.webrtc.sdp.SdpMunger
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.sdp.VoicePlan
import com.aether.core.webrtc.sdp.applyVoice
import com.aether.core.webrtc.session.CallVideoTracks
import com.aether.core.webrtc.session.PeerEvent
import com.aether.core.webrtc.session.PeerSession
import com.aether.core.webrtc.session.PeerSessionConfig
import com.aether.core.webrtc.session.PeerSessionFactory
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.stats.RtcStatsParser
import com.aether.core.webrtc.stats.toEntries
import com.aether.core.webrtc.video.VideoCodecKind
import com.aether.core.webrtc.video.VideoContentKind
import com.aether.core.webrtc.video.VideoLadder
import com.aether.core.webrtc.video.VideoLayerPlanner
import com.aether.core.webrtc.video.VideoSendPlan
import com.aether.core.webrtc.video.applyVideoPlan
import com.aether.core.webrtc.video.fittedTo
import dagger.hilt.android.qualifiers.ApplicationContext
import java.nio.ByteBuffer
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import livekit.org.webrtc.AudioSource
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.Camera2Enumerator
import livekit.org.webrtc.CameraVideoCapturer
import livekit.org.webrtc.CandidatePairChangeEvent
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.IceCandidateErrorEvent
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoSource
import livekit.org.webrtc.VideoTrack

/** Native [PeerSession] on the LiveKit-bundled libwebrtc (Phases 141–150). */
class WebRtcPeerSession(
    private val context: Context,
    private val provider: PeerConnectionFactoryProvider,
    private val config: PeerSessionConfig,
    apm: AudioProcessingConfig,
    private val munger: SdpMunger = SdpMunger(),
    /** Told while the sound of a shared screen goes out with the microphone. */
    private val onSharingSound: (Boolean) -> Unit = {},
) : PeerSession {
    private val _events = MutableSharedFlow<PeerEvent>(extraBufferCapacity = EVENT_BUFFER)
    override val events: Flow<PeerEvent> = _events.asSharedFlow()
    private val _videoTracks = MutableStateFlow(CallVideoTracks())
    override val videoTracks: StateFlow<CallVideoTracks> = _videoTracks.asStateFlow()

    private val factory = provider.factory
    private var profile = config.profile
    private val pendingCandidates = ArrayList<IceCandidate>()

    /** What the other side described last, as it was sent, and which of its DTLS roles goes with it in an answer. */
    private var remote: SessionDescription? = null
    private var remoteSetup: String? = null

    /** One description at a time: retuning the voice must not come between the steps of a real negotiation. */
    private val describing = Mutex()
    private var voice = VoicePlan(VoiceLevel.FLOOR)
    private var appliedVoice: VoicePlan? = null
    private val ladder = VideoLadder()

    private val keyProvider = AetherFrameKeyProvider(config.keyRing)
    private val cryptors = PeerFrameCryptors(factory, keyProvider)

    private val rtcConfiguration = RtcConfigurationFactory.create(config.iceServers, profile, config.relayOnly)

    private val pc: PeerConnection = factory.createPeerConnection(
        rtcConfiguration,
        Observer(),
    ) ?: error("PeerConnection creation failed")

    private val audioSource: AudioSource = provider.createAudioSource(apm)
    private val audioTrack: AudioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, audioSource)

    /**
     * `addTrack`, not `addTransceiver`: only a transceiver made by `addTrack` is matched with the audio section of an
     * offer applied later. With `addTransceiver` the callee's microphone stayed on a transceiver of its own that the
     * answer never mentioned, and the answer was receive-only.
     */
    private val audioSender: RtpSender = pc.addTrack(audioTrack, listOf(STREAM_ID))
    private var remoteParticipantId = config.remoteParticipantId
    private val decrypting = HashSet<String>()
    private var videoTransceiver: RtpTransceiver? = null
    private var camera: CameraVideoCapturer? = null

    /** The side the user chose; it survives turning the camera off and on again. */
    private var wantsFrontCamera = true
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var localVideo: VideoTrack? = null
    private var videoSendAllowed = true
    private var slideshow = false
    private var screen: CallScreenCapturer? = null
    private var screenHelper: SurfaceTextureHelper? = null
    private var screenSource: VideoSource? = null
    private var screenTrack: VideoTrack? = null

    private val dataChannel: DataChannel = pc.createDataChannel(
        DATA_LABEL,
        DataChannel.Init().apply {
            negotiated = true
            id = DATA_CHANNEL_ID
            ordered = true
        },
    )

    init {
        cryptors.encryptSender(audioSender, config.localParticipantId, localKeyIndex())
        config.keyRing.addListener { key -> if (key.participantId == config.localParticipantId) cryptors.useSenderKeyIndex(key.keyIndex) }
        dataChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                if (dataChannel.state() == DataChannel.State.OPEN) _events.tryEmit(PeerEvent.DataChannelOpen)
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                _events.tryEmit(PeerEvent.DataReceived(bytes))
            }
        })
        audioSender.applyVoice(voice.opus)
        // WebRTC begins with 300 kbit/s: on a slow link that line takes half a minute to clear. A fast one is found by probes.
        pc.setBitrate(null, START_BPS, null)
    }

    override suspend fun createOffer(withVideo: Boolean, iceRestart: Boolean): String = describing.withLock {
        ensureVideo(withVideo)
        val constraints = MediaConstraints().apply {
            if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        val offer = awaitCreate { pc.createOffer(it, constraints) }
        val munged = munger.munge(offer.description, VoiceLevel.best(profile).opus, SdpMunger.Role.OFFER)
        awaitSet { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.OFFER, munged)) }
        munged
    }

    override suspend fun createAnswer(withVideo: Boolean): String = describing.withLock {
        ensureVideo(withVideo)
        val answer = awaitCreate { pc.createAnswer(it, MediaConstraints()) }
        val munged = munger.munge(answer.description, VoiceLevel.best(profile).opus, SdpMunger.Role.ANSWER)
        awaitSet { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.ANSWER, munged)) }
        remoteSetup = if (SETUP.find(munged)?.groupValues?.get(1) == ACTIVE) PASSIVE else ACTIVE
        munged
    }

    override suspend fun setRemoteOffer(sdp: String) = setRemote(SessionDescription.Type.OFFER, sdp)

    override suspend fun setRemoteAnswer(sdp: String) = setRemote(SessionDescription.Type.ANSWER, sdp)

    override fun bindParticipant(participantId: String) {
        remoteParticipantId = participantId
    }

    private suspend fun setRemote(type: SessionDescription.Type, sdp: String) = describing.withLock {
        val plan = voice
        awaitSet { pc.setRemoteDescription(it, SessionDescription(type, munger.mungeRemote(sdp, plan))) }
        remote = SessionDescription(type, sdp)
        remoteSetup = null
        appliedVoice = plan
        pendingCandidates.forEach { pc.addIceCandidate(it) }
        pendingCandidates.clear()
    }

    /**
     * Packet length and redundancy are only read from the other side's description. So we negotiate with ourselves: a new
     * offer of ours, answered with what the other side said last. It changes nothing the other side would have to know,
     * costs no traffic and leaves no gap in the sound (`tools/weaklink`).
     */
    override suspend fun applyVoice(plan: VoicePlan) {
        voice = plan
        audioSender.applyVoice(plan.opus)
        updatePatience()
        describing.withLock { retune() }
    }

    private suspend fun retune() {
        val said = remote ?: return
        val plan = voice
        // While an offer is out its answer will be applied with the new plan anyway.
        if (plan == appliedVoice || pc.signalingState() != PeerConnection.SignalingState.STABLE) return
        val answer = if (said.type == SessionDescription.Type.ANSWER) {
            said.description
        } else {
            said.description.replace(SETUP, "a=setup:${remoteSetup ?: return}")
        }
        try {
            val offer = awaitCreate { pc.createOffer(it, MediaConstraints()) }
            // Something new of ours is waiting for a real offer, which will also bring the new plan.
            if (sections(offer.description) != sections(answer)) return
            awaitSet { pc.setLocalDescription(it, offer) }
            val munged = munger.mungeRemote(answer, plan)
            awaitSet { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, munged)) }
            appliedVoice = plan
        } catch (e: CancellationException) {
            // It is an IllegalStateException too. The call has ended meanwhile, and touching its connection now crashes the app.
            throw e
        } catch (e: IllegalStateException) {
            SafeLogger.w(TAG, e) { "voice not retuned" }
            // Not again for this plan: the call goes on as it was.
            appliedVoice = plan
            if (pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                awaitSet { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.ROLLBACK, "")) }
            }
        }
    }

    private fun sections(sdp: String): Int = sdp.lineSequence().count { it.startsWith("m=") }

    private fun updatePatience() {
        val patient = voice.level == VoiceLevel.FLOOR || profile == CallNetworkProfile.SURVIVAL_2G
        val wanted = RtcConfigurationFactory.unwritableMs(patient)
        if (rtcConfiguration.iceUnwritableTimeMs == wanted) return
        rtcConfiguration.iceUnwritableTimeMs = wanted
        reconfigure()
    }

    private var iceServers = config.iceServers

    override fun updateIceServers(servers: List<IceServerSpec>) {
        if (servers == iceServers) return
        iceServers = servers
        rtcConfiguration.iceServers = RtcConfigurationFactory.native(servers)
        reconfigure()
    }

    private fun reconfigure() {
        if (!pc.setConfiguration(rtcConfiguration)) SafeLogger.w(TAG) { "connection settings not changed" }
    }

    override fun onUplink(bps: Long) {
        if (ladder.onUplink(bps)) applyVideoPlan()
    }

    override fun addRemoteCandidate(candidate: IceCandidateSpec) {
        val ice = IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.candidate)
        if (remote != null) pc.addIceCandidate(ice) else pendingCandidates += ice
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        audioTrack.setEnabled(enabled)
    }

    override fun setPlaybackEnabled(enabled: Boolean) {
        pc.receivers.mapNotNull { it.track() as? AudioTrack }.forEach { it.setEnabled(enabled) }
    }

    override suspend fun setCameraEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            stopCamera()
            return true
        }
        if (localVideo != null) return true
        val enumerator = Camera2Enumerator(context)
        val name = CameraChoice.pick(enumerator.deviceNames.toList(), wantsFrontCamera, enumerator::isFrontFacing)
            ?: return false
        val capturer = enumerator.createCapturer(name, null) ?: return false
        val helper = SurfaceTextureHelper.create(CAPTURE_THREAD, provider.eglBase.eglBaseContext)
        val source = factory.createVideoSource(false)
        capturer.initialize(helper, context, source.capturerObserver)
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, profile)
        capturer.startCapture(
            plan.captureWidth.coerceAtLeast(MIN_W),
            plan.captureHeight.coerceAtLeast(MIN_H),
            plan.captureFps.coerceAtLeast(MIN_FPS),
        )
        val track = factory.createVideoTrack(VIDEO_TRACK_ID, source)
        camera = capturer
        surfaceHelper = helper
        videoSource = source
        localVideo = track
        sendVideo(track)
        applyVideoPlan()
        _videoTracks.value = _videoTracks.value.copy(local = track)
        return true
    }

    override suspend fun switchCamera(): Boolean {
        val capturer = camera ?: return false
        // Named, not the capturer's own cycle: that walks every lens, so a phone with two back cameras would not flip.
        val enumerator = Camera2Enumerator(context)
        val target = CameraChoice.opposite(enumerator.deviceNames.toList(), wantsFrontCamera, enumerator::isFrontFacing)
            ?: return false
        return suspendCancellableCoroutine { cont ->
            capturer.switchCamera(
                object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                        wantsFrontCamera = isFrontCamera
                        cont.resume(true)
                    }

                    override fun onCameraSwitchError(errorDescription: String?) = cont.resume(false)
                },
                target,
            )
        }
    }

    override fun setVideoSendAllowed(allowed: Boolean, slideshow: Boolean) {
        videoSendAllowed = allowed
        this.slideshow = slideshow
        applyVideoPlan()
    }

    override fun applyNetworkProfile(profile: CallNetworkProfile) {
        this.profile = profile
        updatePatience()
        applyVideoPlan()
    }

    override fun remoteOffersVideo(sdp: String): Boolean = SdpInspector.authorSends(sdp, "video")

    override suspend fun startScreenShare(request: ScreenShareRequest, onStopped: () -> Unit): Boolean {
        stopScreenShare()
        val capturer = CallScreenCapturer(context, request.projectionData, onStopped)
        val helper = SurfaceTextureHelper.create(SCREEN_THREAD, provider.eglBase.eglBaseContext)
        val source = factory.createVideoSource(true)
        try {
            capturer.initialize(helper, context, source.capturerObserver)
            val (width, height) = capturer.captureSize
            capturer.startCapture(width, height, VideoLayerPlanner.SCREEN_FPS)
        } catch (e: RuntimeException) {
            // SecurityException (consent reused/revoked) or IllegalStateException (no mediaProjection FGS).
            SafeLogger.w(TAG, e) { "screen capture refused" }
            capturer.dispose()
            source.dispose()
            helper.dispose()
            return false
        }
        // Not before: a refused capture leaves the camera as it was.
        stopCamera()
        val track = factory.createVideoTrack(SCREEN_TRACK_ID, source)
        screen = capturer
        screenHelper = helper
        screenSource = source
        screenTrack = track
        sendVideo(track)
        applyVideoPlan()
        _videoTracks.value = _videoTracks.value.copy(local = track)
        val projection = capturer.mediaProjection.takeIf { request.systemAudioSupported }
        onSharingSound(projection != null && provider.screenAudioMixer.attach(context, projection))
        return true
    }

    override fun stopScreenShare() {
        val capturer = screen ?: return
        provider.screenAudioMixer.detach()
        onSharingSound(false)
        try {
            capturer.stopCapture()
        } catch (e: InterruptedException) {
            SafeLogger.w(TAG, e) { "screen capture stop interrupted" }
            Thread.currentThread().interrupt()
        }
        videoTransceiver?.sender?.setTrack(null, false)
        capturer.dispose()
        screenTrack?.dispose()
        screenSource?.dispose()
        screenHelper?.dispose()
        screen = null
        screenTrack = null
        screenSource = null
        screenHelper = null
        applyVideoPlan()
        _videoTracks.value = _videoTracks.value.copy(local = null)
    }

    override suspend fun stats(): CallStatsSample? = suspendCancellableCoroutine { cont ->
        pc.getStats { report -> cont.resume(RtcStatsParser.parse((report.timestampUs / MICROS).toLong(), report.toEntries())) }
    }

    override fun sendData(bytes: ByteArray): Boolean =
        dataChannel.state() == DataChannel.State.OPEN && dataChannel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))

    override fun close() {
        stopScreenShare()
        stopCamera()
        cryptors.dispose()
        dataChannel.unregisterObserver()
        dataChannel.dispose()
        pc.close()
        pc.dispose()
        audioSource.dispose()
        keyProvider.dispose()
        _videoTracks.value = CallVideoTracks()
    }

    private var videoEncrypted = false

    /**
     * The native cryptor reads the kind of the sender's track and crashes when there is none, so it can only be attached
     * after the first track. Until it is, that track is off and sends black, never an unencrypted picture.
     */
    private fun sendVideo(track: VideoTrack) {
        ensureVideo(true)
        val sender = videoTransceiver?.sender ?: return
        if (videoEncrypted) {
            sender.setTrack(track, false)
            return
        }
        track.setEnabled(false)
        sender.setTrack(track, false)
        cryptors.encryptSender(sender, config.localParticipantId, localKeyIndex())
        videoEncrypted = true
        track.setEnabled(true)
    }

    private fun ensureVideo(withVideo: Boolean) {
        val transceiver = videoTransceiver
        if (transceiver == null) {
            if (!withVideo && !remoteDescriptionHasVideo()) return
            // An offer with video already made a transceiver for its video section; ours must be that one, or the answer
            // would not send our camera.
            val offered = pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !it.isStopped }
            if (offered != null) {
                offered.setDirection(direction(withVideo))
                videoTransceiver = offered
                return
            }
            val init = RtpTransceiver.RtpTransceiverInit(direction(withVideo), listOf(STREAM_ID))
            videoTransceiver = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, init)
        } else {
            transceiver.setDirection(direction(withVideo))
        }
    }

    private fun localKeyIndex(): Int = config.keyRing.current(config.localParticipantId)?.keyIndex ?: 0

    private fun remoteDescriptionHasVideo(): Boolean =
        pc.remoteDescription?.description?.let { SdpInspector.direction(it, "video") != null } ?: false

    private fun direction(send: Boolean) =
        if (send) RtpTransceiver.RtpTransceiverDirection.SEND_RECV else RtpTransceiver.RtpTransceiverDirection.RECV_ONLY

    private fun applyVideoPlan() {
        val sender = videoTransceiver?.sender ?: return
        val plan = videoPlan().fittedTo(ladder.size, ladder.maxBitrateBps)
        val sending = videoSendAllowed && (localVideo != null || screenTrack != null)
        val effective = if (sending) plan else plan.copy(layers = plan.layers.map { it.copy(active = false) })
        sender.applyVideoPlan(effective)
    }

    private fun videoPlan(): VideoSendPlan {
        val capturer = screen ?: return VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.CAMERA, profile)
        val (width, height) = capturer.captureSize
        val plan = VideoLayerPlanner.plan(VideoCodecKind.H264, VideoContentKind.SCREEN_SHARE, profile, captureShort = minOf(width, height))
        return if (slideshow) VideoLayerPlanner.slideshow(plan) else plan
    }

    private fun stopCamera() {
        val capturer = camera ?: return
        try {
            capturer.stopCapture()
        } catch (e: InterruptedException) {
            SafeLogger.w(TAG, e) { "camera stop interrupted" }
            Thread.currentThread().interrupt()
        }
        videoTransceiver?.sender?.setTrack(null, false)
        capturer.dispose()
        localVideo?.dispose()
        videoSource?.dispose()
        surfaceHelper?.dispose()
        camera = null
        localVideo = null
        videoSource = null
        surfaceHelper = null
        _videoTracks.value = _videoTracks.value.copy(local = null)
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            val mapped = when (state) {
                PeerConnection.IceConnectionState.CHECKING -> IceLinkState.CHECKING
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> IceLinkState.CONNECTED
                PeerConnection.IceConnectionState.DISCONNECTED -> IceLinkState.DISCONNECTED
                PeerConnection.IceConnectionState.FAILED -> IceLinkState.FAILED
                PeerConnection.IceConnectionState.CLOSED -> IceLinkState.CLOSED
                else -> IceLinkState.NEW
            }
            _events.tryEmit(PeerEvent.IceState(mapped))
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate) {
            SafeLogger.d(TAG) { "local candidate ${candidateSummary(candidate.sdp)} on ${candidate.adapterType}" }
            _events.tryEmit(PeerEvent.LocalCandidate(IceCandidateSpec(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)))
        }

        /** Which path carries the call, and how long it had been silent: what tells a dead path from a slow one. */
        override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
            SafeLogger.i(TAG) {
                "path ${candidateSummary(event.local.sdp)} on ${event.local.adapterType} to ${candidateSummary(event.remote.sdp)}, " +
                    "silent ${event.estimatedDisconnectedTimeMs} ms: ${event.reason}"
            }
        }

        /** The code alone: the event's address and URL name hosts. */
        override fun onIceCandidateError(event: IceCandidateErrorEvent) {
            SafeLogger.i(TAG) { "candidate gathering failed: ${event.errorCode}" }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit

        override fun onTrack(transceiver: RtpTransceiver) {
            val receiver: RtpReceiver = transceiver.receiver
            // Renegotiation reports the same receiver again; it keeps the cryptor it has.
            if (decrypting.add(receiver.id())) cryptors.decryptReceiver(receiver, remoteParticipantId)
            val track = receiver.track()
            if (track is VideoTrack) _videoTracks.value = _videoTracks.value.copy(remote = track)
        }
    }

    private suspend fun awaitCreate(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { cont ->
        start(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String?) = cont.resumeWithException(IllegalStateException("createSdp: $error"))
            override fun onSetFailure(error: String?) = Unit
        })
    }

    private suspend fun awaitSet(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { cont ->
        start(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onCreateFailure(error: String?) = Unit
            override fun onSetFailure(error: String?) = cont.resumeWithException(IllegalStateException("setSdp: $error"))
        })
    }

    private companion object {
        const val START_BPS = 20_000
        const val TAG = "PeerSession"
        const val EVENT_BUFFER = 128
        const val AUDIO_TRACK_ID = "aether-audio"
        const val VIDEO_TRACK_ID = "aether-video"
        const val STREAM_ID = "aether"
        const val DATA_LABEL = "aether-ctl"
        const val DATA_CHANNEL_ID = 0
        const val CAPTURE_THREAD = "AetherCapture"
        const val SCREEN_THREAD = "AetherScreen"
        const val SCREEN_TRACK_ID = "aether-screen"
        const val ACTIVE = "active"
        const val PASSIVE = "passive"
        val SETUP = Regex("a=setup:(\\w+)")
        const val MICROS = 1_000.0
        const val MIN_W = 640
        const val MIN_H = 360
        const val MIN_FPS = 15
    }
}

/** Hilt-provided factory for native peer sessions. */
class WebRtcPeerSessionFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val provider: PeerConnectionFactoryProvider,
    private val noiseSuppression: NoiseSuppressionController,
) : PeerSessionFactory {
    override fun create(config: PeerSessionConfig): PeerSession {
        noiseSuppression.attachTo(provider.audioProcessing)
        return WebRtcPeerSession(
            context,
            provider,
            config,
            noiseSuppression.sourceConfig(),
            onSharingSound = noiseSuppression::setSharingSound,
        )
    }
}
