package com.aether.core.webrtc.group

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionController
import com.aether.core.webrtc.audio.route
import com.aether.core.webrtc.audio.spatial.SpatialAudioOutput
import com.aether.core.webrtc.audio.spatial.SpatialMixer
import com.aether.core.webrtc.degradation.AudioFirstDegradationFsm
import com.aether.core.webrtc.e2ee.AetherFrameKeyProvider
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.CallMediaKeyRing
import com.aether.core.webrtc.e2ee.useSenderKeyIndex
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PeerConnectionFactoryProvider
import com.aether.core.webrtc.ice.OwnRoom
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.screenshare.ScreenCaptureGeometry
import com.aether.core.webrtc.screenshare.SharedScreen
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.LinkMetricsTracker
import com.aether.core.webrtc.stats.RtcStatsParser
import com.aether.core.webrtc.stats.StatsEntry
import com.aether.core.webrtc.stats.toEntries
import com.aether.core.webrtc.util.monotonicMillis
import com.aether.core.webrtc.video.VideoCodecKind
import com.aether.core.webrtc.video.VideoLayerPlanner
import com.aether.core.webrtc.video.VideoSendPlan
import com.aether.core.webrtc.video.applyLayers
import com.aether.core.webrtc.video.shrinkLowLayer
import com.aether.core.webrtc.video.toLiveKitDefaults
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.audio.ScreenAudioCapturer
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoQuality
import io.livekit.android.room.track.VideoTrack
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import livekit.LivekitModels
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.PeerConnection

/** A decrypted data message from another member. */
class GroupDataMessage(val fromParticipantId: String, val topic: String, val payload: ByteArray)

/**
 * One E2EE LiveKit group call (Phase 153). Media frames are encrypted by libwebrtc's frame cryptor with per-sender
 * keys from [CallMediaKeyRing] (via [AetherFrameKeyProvider]); the SFU never sees keys, which travel over the Signal
 * channel ([CallKeyDistributor]). Membership changes draw a fresh local key. Video is subscribed selectively for the
 * tiles on screen ([setVisibleTiles] → [TileSubscriptionPlanner]); dynacast lets publishers pause unwatched layers.
 * All room calls run on [dispatcher] (single-threaded).
 */
class LiveKitGroupCall(
    private val context: Context,
    val roomId: String,
    private val grant: GroupCallGrant,
    private val localParticipantId: String,
    private val localName: String,
    private val keyDistributor: CallKeyDistributor,
    private val network: CallNetworkSignals,
    private val noiseSuppression: NoiseSuppressionController,
    /** Relay-only ICE ("protect IP address"): the SFU only sees the TURN server's address. */
    private val relayOnly: Boolean = false,
    private val clock: Clock,
    audioTaps: CallAudioTaps,
    dispatcher: CoroutineDispatcher,
    /** Opus bitrate cap for the microphone (8 kbps for push-to-talk, Phase 158); `null` = LiveKit default. */
    audioBitrateBps: Int? = null,
    linkKey: ByteArray? = null,
    /** Whether a participant of the room belongs to the call: nobody else gets this device's media key. */
    private val admits: suspend (participantId: String) -> Boolean = { true },
    eglBase: () -> EglBase? = { SharedScreen.roomEgl },
    /** Set on a self-hosted gateway, which only its own client and relay reach. */
    private val own: OwnRoom? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val keyRing = CallMediaKeyRing(localParticipantId, linkKey)

    init {
        // The key provider below is native, and this may be the first call of the process: LiveKit loads the library later.
        PeerConnectionFactoryProvider.initializeGlobals(context)
    }

    private val keyProvider = AetherFrameKeyProvider(keyRing)
    private val sealer = GroupDataSealer(keyRing)
    private val _state = MutableStateFlow(GroupCallState(roomId, GroupCallPhase.CONNECTING))
    val state: StateFlow<GroupCallState> = _state.asStateFlow()
    private val _data = MutableSharedFlow<GroupDataMessage>(extraBufferCapacity = DATA_BUFFER)
    val dataMessages: SharedFlow<GroupDataMessage> = _data.asSharedFlow()
    private var visibleTiles: List<TileViewport> = emptyList()

    /** Raise-hand and reactions (Phase 154). */
    val interactions = GroupCallInteractions(
        scope = scope,
        clock = clock,
        localParticipantId = localParticipantId,
        incoming = dataMessages,
        publish = { topic, payload -> send(topic, payload) },
        onHand = { id, raised -> setHandRaised(id, raised) },
    )
    private var audioOnlySaver = false

    /** The key our tracks are encrypted with: the latest one the others were sent. */
    private var sendKeyIndex = 0
    private val joinOrder = HashMap<String, Int>()

    /** The LiveKit room, for `room.initVideoRenderer(...)` in the call UI. */
    val room: Room = LiveKit.create(
        context,
        RoomOptions(
            adaptiveStream = false,
            dynacast = true,
            e2eeOptions = E2EEOptions(keyProvider, LivekitModels.Encryption.Type.GCM),
            audioTrackPublishDefaults = AudioTrackPublishDefaults(
                // Until the voice is tuned.
                audioBitrate = audioBitrateBps ?: VoiceLevel.FLOOR.opus.maxAverageBitrate,
                dtx = true,
                // Does not fit through 16 kbit/s, and cannot be turned off during a call: the server goes silent when plain Opus
                // and RED change places. Lost packets are sent again instead.
                red = false,
            ),
        ),
        LiveKitOverrides(
            okHttpClient = own?.http,
            eglBase = eglBase(),
            audioOptions = AudioOptions(
                // Decoded room audio also feeds live captions (Phase 157).
                javaAudioDeviceModuleCustomizer = { builder ->
                    builder.setPlaybackSamplesReadyCallback { s -> audioTaps.onPlayback(s.sampleRate, s.channelCount, s.data) }
                },
                audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = noiseSuppression.processor),
            ),
        ),
    ).apply {
        // This telemetry for the LiveKit server reads the camera track while leaving disposes it, which crashes the app.
        @Suppress("VisibleForTests") // The only switch LiveKit has for it.
        enableMetrics = false
    }

    private val audioSwitch = room.audioHandler as? AudioSwitchHandler

    init {
        // Set before connecting: the handler starts with the room and reports the devices it finds then.
        audioSwitch?.audioDeviceChangeListener = { devices, selected ->
            _state.update {
                it.copy(audioRoute = selected?.route, audioRoutes = devices.map { d -> d.route }.distinct().toImmutableList())
            }
        }
    }

    fun selectAudioRoute(route: AudioRoute) = scope.launch {
        val handler = audioSwitch ?: return@launch
        handler.availableAudioDevices.firstOrNull { it.route == route }?.let(handler::selectDevice)
    }

    fun switchCamera() = scope.launch {
        val track = room.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack ?: return@launch
        val front = !_state.value.frontCamera
        track.switchCamera(position = if (front) CameraPosition.FRONT else CameraPosition.BACK)
        _state.update { it.copy(frontCamera = front) }
    }

    fun connect(video: Boolean, micEnabled: Boolean = true) = scope.launch {
        scope.launch { room.events.events.collect(::onRoomEvent) }
        scope.launch {
            keyDistributor.incoming.collect { incoming ->
                if (incoming.envelope.callId.contentEquals(grant.callId) && admits(incoming.fromParticipant)) {
                    val taken = keyRing.acceptRemote(incoming)
                    SafeLogger.d(TAG) { "media key ${incoming.envelope.keyIndex} received, taken: $taken" }
                }
            }
        }
        try {
            // `connect` itself always returns null, which is also what a timeout looks like.
            withTimeoutOrNull(STUCK_MS) {
                room.connect(grant.url, grant.token, ConnectOptions(autoSubscribe = false, rtcConfig = relayOnlyConfig()))
                true
            } ?: error("no answer from the room's server")
            startWith(VOICE_START_BPS)
            // A button pressed while the room was still connecting wins over how the call was joined.
            room.localParticipant.setMicrophoneEnabled(micChosen ?: micEnabled)
            tuneVoiceSoon()
            cameraWanted = cameraChosen ?: video
            scoutLink()
            applyCamera()
            scope.launch { rekey() }
            applySubscriptions()
            refresh()
            scope.launch {
                network.profile.collect {
                    voice.onProfile(it)
                    applySubscriptions()
                    applyCamera()
                    screenTrack?.applyLayers(screenPlan())
                }
            }
            scope.launch { network.handovers.collect { voice.onNetwork() } }
            scope.launch {
                while (true) {
                    delay(LEVEL_REFRESH_MS)
                    refresh()
                }
            }
            scope.launch {
                while (true) {
                    delay(RTT_REFRESH_MS)
                    scoutLink()
                    measure()
                    tuneVoice()
                    if (waiting) applySubscriptions()
                    keepSharing()
                }
            }
            scope.launch { giveUpWhenStuck() }
            scope.launch {
                while (true) {
                    delay(MEMBER_CHECK_MS)
                    checkKeyHolders()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "group call connect failed" }
            _state.update { it.copy(phase = GroupCallPhase.ENDED, error = "Couldn't join the call") }
            // The connection may already be half there, and must not outlive the threads that `release` takes from it.
            room.disconnect()
            release()
        }
    }

    fun setMicEnabled(enabled: Boolean) = scope.launch {
        micChosen = enabled
        room.localParticipant.setMicrophoneEnabled(enabled)
        if (enabled) tuneVoiceSoon()
        refresh()
    }

    fun setCameraEnabled(enabled: Boolean) = scope.launch {
        cameraChosen = enabled
        cameraWanted = enabled
        applyCamera()
        refresh()
    }

    /**
     * WebRTC takes any link to carry 300 kbit/s at first, and the full size pictures that begin with that keep a slow one
     * busy for half a minute. With this much there is only the smallest, and probes find a fast link within seconds.
     */
    private fun startWith(bps: Int) = LiveKitPublisher.use(room) { it.setBitrate(null, bps, null) }

    /** What the user asked for, and what the camera button shows: on a network too slow for video the camera waits. */
    private var cameraWanted = false
    private var cameraChosen: Boolean? = null
    private var micChosen: Boolean? = null

    private suspend fun applyCamera() {
        val local = room.localParticipant
        val fits = network.profile.value.allowsVideo && uplink.state.videoAllowed && voice.cameraFits
        if (cameraWanted && !fits) {
            // What the user asked for stays: the camera comes back with the connection.
            if (local.isCameraEnabled) local.setCameraEnabled(false)
            return
        }
        // LiveKit updates isCameraEnabled late, so switching off is never skipped.
        if (cameraWanted && local.isCameraEnabled) return
        if (cameraWanted && screenTrack == null) startWith(CAMERA_START_BPS)
        val applied = try {
            local.setCameraEnabled(cameraWanted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "camera not switched" }
            false
        } catch (e: NotImplementedError) {
            // What LiveKit throws when it finds no camera on the device.
            SafeLogger.w(TAG, e) { "no camera" }
            false
        }
        if (!applied) cameraWanted = false
    }

    fun setAudioOnlySaver(enabled: Boolean) = scope.launch {
        audioOnlySaver = enabled
        applySubscriptions()
    }

    /** Reports the tiles on screen (in priority order) so off-screen video is unsubscribed. */
    fun setVisibleTiles(tiles: List<TileViewport>) = scope.launch {
        visibleTiles = tiles
        applySubscriptions()
    }

    /** Sends an E2EE data message to everyone ([reliable]: ordered/retransmitted, else lossy). */
    fun send(topic: String, payload: ByteArray, reliable: Boolean = true) = scope.launch {
        val sealed = sealer.seal(topic, payload) ?: return@launch
        val reliability = if (reliable) DataPublishReliability.RELIABLE else DataPublishReliability.LOSSY
        room.localParticipant.publishData(sealed, reliability, topic)
    }

    /**
     * Phase 155: presents the screen at 1080p @ 10 fps (resolution-preserving) with a smaller layer for weak internet
     * ([VideoLayerPlanner.roomScreenShare]), optionally mixing system audio into the microphone track (Android 10+).
     * Call through [GroupCallManager.startScreenShare], which first moves the foreground service to the mediaProjection
     * type.
     */
    fun startScreenShare(shared: SharedScreen) = scope.launch {
        if (screen != null) return@launch
        reportShareProblem(null)
        val problem = when {
            !screenPlan().enabled -> ScreenShareProblem.WEAK_NETWORK
            !publishScreen(shared) -> ScreenShareProblem.REFUSED
            else -> null
        }
        if (problem != null) reportShareProblem(problem)
        refresh()
    }

    /** Goes on with a screen that was shared in the room lost before this one, once this one is connected and fast enough. */
    fun resumeScreenShare(shared: SharedScreen) = scope.launch {
        screen = shared
        shareGapSeconds = SHARE_GAP_SECONDS
    }

    /** Shares again what should be shared and is not: after a lost room, or a reconnect that could not publish it. */
    private suspend fun keepSharing() {
        val shared = screen ?: return
        if (publishingScreen || room.localParticipant.isScreenShareActive()) {
            shareGapSeconds = 0
            return
        }
        // LiveKit may be publishing it again itself just now.
        if (_state.value.phase != GroupCallPhase.CONNECTED || ++shareGapSeconds < SHARE_GAP_SECONDS || !screenPlan().enabled) return
        shareGapSeconds = 0
        closeTrack()
        if (!publishScreen(shared)) screen = shared.takeIf { it.running }
        refresh()
    }

    private suspend fun publishScreen(shared: SharedScreen): Boolean = try {
        publishingScreen = true
        screen = shared
        captureAndPublish(shared)
    } finally {
        publishingScreen = false
    }

    private suspend fun captureAndPublish(shared: SharedScreen): Boolean {
        val local = room.localParticipant
        // The capture has a size of its own, which changes when the phone is turned; LiveKit would crop it to this one.
        val options = LocalVideoTrackOptions(
            isScreencast = true,
            captureParams = ScreenCaptureGeometry.run { VideoCaptureParameter(MAX_SHORT, MAX_LONG, FPS, adaptOutputToDimensions = false) },
        )
        val track = local.createVideoTrack("screen", shared.source(), options)
        screenTrack = track
        val published = try {
            track.startCapture()
            local.publishVideoTrack(track, VideoTrackPublishOptions(null, screenPlan().toLiveKitDefaults(), Track.Source.SCREEN_SHARE))
        } catch (e: CancellationException) {
            closeScreen()
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "screen share failed" }
            false
        }
        if (!published) {
            closeScreen()
            return false
        }
        // Stopped by the user before the room had taken it.
        if (screenTrack !== track) return true
        track.applyLayers(screenPlan())
        if (shared.withSystemAudio) attachSystemAudio(shared)
        return true
    }

    /** Takes the screen out of the room; its capture is ended by [GroupCallManager]. */
    fun stopScreenShare() = scope.launch {
        closeScreen()
        refresh()
    }

    private fun closeScreen() {
        screen = null
        closeTrack()
    }

    private fun closeTrack() {
        val track = screenTrack ?: return
        screenTrack = null
        detachSystemAudio()
        room.localParticipant.unpublishTrack(track)
        // Not published yet: nothing has stopped it.
        track.stop()
        track.dispose()
    }

    private fun screenPlan(): VideoSendPlan {
        val captureShort = screen?.captureSize?.let { (width, height) -> minOf(width, height) } ?: ScreenCaptureGeometry.MAX_SHORT
        val plan = VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, network.profile.value, captureShort)
        return if (smallest) VideoLayerPlanner.smallestFirst(plan) else plan
    }

    private var shareProblemJob: Job? = null

    private fun reportShareProblem(problem: ScreenShareProblem?) {
        shareProblemJob?.cancel()
        _state.update { it.copy(screenShareProblem = problem) }
        if (problem == null) return
        shareProblemJob = scope.launch {
            delay(SHARE_PROBLEM_MS)
            _state.update { it.copy(screenShareProblem = null) }
        }
    }

    /** What should be shared, also while the room does not have it. */
    private var screen: SharedScreen? = null
    private var shareGapSeconds = 0

    /** Our screen in this room, from the moment it is being published. */
    private var screenTrack: LocalVideoTrack? = null
    private var publishingScreen = false
    private var screenAudio: ScreenAudioCapturer? = null

    // ------------------------------------------------------------------------------------------ Phase 156

    private val spatialMixer = SpatialMixer()
    private val spatialOutput = SpatialAudioOutput(spatialMixer)
    private val spatialSinks = HashMap<String, Pair<RemoteAudioTrack, AudioTrackSink>>()

    /**
     * Binaural mode: each member's decoded audio is diverted from the normal mixer (track volume 0, sink tapped) into
     * the [SpatialMixer] and played on a stereo track with its own semicircle position. Offer it only on headphones
     * ([SpatialAudioOutput.availableOn]).
     */
    fun setSpatialAudio(enabled: Boolean) = scope.launch {
        _state.update { it.copy(spatialAudio = enabled) }
        syncSpatial()
    }

    private fun syncSpatial() {
        if (!_state.value.spatialAudio) {
            if (spatialSinks.isEmpty()) return
            spatialSinks.values.forEach { (track, sink) ->
                track.removeSink(sink)
                track.setVolume(1.0)
            }
            spatialSinks.clear()
            spatialOutput.stop()
            return
        }
        val tracks = room.remoteParticipants.values.mapNotNull { p ->
            val id = p.identity?.value ?: return@mapNotNull null
            val track = p.getTrackPublication(Track.Source.MICROPHONE)?.track as? RemoteAudioTrack ?: return@mapNotNull null
            id to track
        }.sortedBy { (id, _) -> joinOrder[id] ?: Int.MAX_VALUE }
        spatialMixer.setSources(tracks.map { it.first })
        val current = tracks.toMap()
        spatialSinks.entries.removeAll { (id, attached) ->
            val stale = current[id] !== attached.first
            if (stale) {
                attached.first.removeSink(attached.second)
                attached.first.setVolume(1.0)
            }
            stale
        }
        tracks.forEach { (id, track) ->
            if (id in spatialSinks) return@forEach
            val sink = spatialOutput.sinkFor(id)
            track.addSink(sink)
            track.setVolume(0.0)
            spatialSinks[id] = track to sink
        }
        spatialOutput.start()
    }

    private fun attachSystemAudio(shared: SharedScreen) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        // Playback capture records through the audio stack and needs the microphone grant held for the call.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val capturer = ScreenAudioCapturer(shared.mediaProjection ?: return)
        screenAudio = capturer
        micTrack()?.setAudioBufferCallback(capturer)
        noiseSuppression.setSharingSound(true)
    }

    private fun detachSystemAudio() {
        val capturer = screenAudio ?: return
        screenAudio = null
        micTrack()?.setAudioBufferCallback(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) capturer.releaseAudioResources()
        noiseSuppression.setSharingSound(false)
    }

    private fun micTrack(): LocalAudioTrack? =
        room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack

    /** Video track of a member for the renderer (`null` while unsubscribed). */
    fun videoTrack(participantId: String, screenShare: Boolean = false): VideoTrack? {
        val source = if (screenShare) Track.Source.SCREEN_SHARE else Track.Source.CAMERA
        val participant: Participant = if (participantId == localParticipantId) {
            room.localParticipant
        } else {
            room.remoteParticipants.values.firstOrNull { it.identity?.value == participantId } ?: return null
        }
        return participant.trackPublications.values.firstOrNull { it.source == source }?.track as? VideoTrack
    }

    fun leave() = scope.launch {
        room.disconnect()
        _state.update { it.copy(phase = GroupCallPhase.ENDED) }
        release()
    }

    /**
     * LiveKit's own way back into a room can stop for good: it misses that a try failed when that happens at once, as it
     * does without any network. Whoever holds this call then joins the room anew, for as long as it takes.
     */
    private suspend fun giveUpWhenStuck() {
        var lostFor = 0L
        while (lostFor < STUCK_MS) {
            delay(RTT_REFRESH_MS)
            lostFor = if (LiveKitPublisher.isConnected(room)) 0 else lostFor + RTT_REFRESH_MS
        }
        SafeLogger.w(TAG) { "the room did not come back: joining it anew" }
        // First: what LiveKit says about disconnecting would count as the end of the call.
        _state.update { it.copy(phase = GroupCallPhase.ENDED, dropped = true) }
        room.disconnect()
        release()
    }

    private fun release() {
        spatialOutput.stop()
        detachSystemAudio()
        // The capture may go on in the next room, and must not reach the video source that goes away with this one.
        screenTrack?.capturer?.stopCapture()
        screenTrack = null
        screen = null
        room.release()
        sealer.close()
        keyProvider.dispose()
        keyRing.clear()
        scope.cancel()
    }

    /** Corrects a network that was wrongly classed as slow, which would keep the camera off for the whole call. */
    private fun measure() {
        room.getPublisherRTCStats { report ->
            val entries = report.toEntries()
            val sample = RtcStatsParser.parse(clock.monotonicMillis(), entries)
            sample.roundTripTimeMs?.let { network.onCallRtt(it.toLong()) }
            scope.launch {
                onUplink(upTracker.update(sample))
                keepHeard(entries)
            }
        }
        room.getSubscriberRTCStats { report ->
            val sample = RtcStatsParser.parse(clock.monotonicMillis(), report.toEntries())
            scope.launch {
                val before = voice.pictures
                voice.onDownlink(downTracker.update(sample), picturesToShow, room.remoteParticipants.size)
                if (voice.pictures != before) applySubscriptions()
            }
        }
    }

    private suspend fun onUplink(metrics: LinkMetrics) {
        if (_state.value.phase != GroupCallPhase.CONNECTED) return
        val sendsVideo = room.localParticipant.isCameraEnabled || screenTrack != null
        voice.onUplink(metrics, videoBps = if (sendsVideo) GroupVoice.SMALLEST_PICTURE_BPS else 0)
        if (voice.look && screenTrack == null) startWith(PictureOffer.LOOK_BPS)
        val before = uplink.state.videoAllowed
        // Without a picture to send there is nothing to give up, and nothing that would show a better link either.
        if (cameraWanted && uplink.onMetrics(metrics).videoAllowed != before) applyCamera()
    }

    private suspend fun scoutLink() {
        val before = voice.cameraFits
        voice.onSecond(picturesToShow, room.remoteParticipants.size, cameraWanted)
        if (cameraWanted && voice.cameraFits != before) applyCamera()
        // Not in the way of the rest: LiveKit holds on to a packet for many seconds while the connection is gone.
        if (voice.askForSpeed && LiveKitPublisher.isConnected(room)) scope.launch { askForSpeed() }
    }

    private val linkPair = LinkPair()
    private var speedAsked = 0

    /** The members take turns, as one of them may have a slower link than we do. */
    private suspend fun askForSpeed() {
        val members = room.remoteParticipants.values.mapNotNull { it.identity }.sortedBy { it.value }
        if (members.isNotEmpty()) sendPair(linkPair.ask(), members[speedAsked++ % members.size])
    }

    private suspend fun sendPair(packets: List<ByteArray>, to: Participant.Identity) {
        // Sealed first: the two have to leave together.
        packets.mapNotNull { sealer.seal(LinkPair.TOPIC, it) }
            .forEach { room.localParticipant.publishData(it, DataPublishReliability.LOSSY, LinkPair.TOPIC, listOf(to)) }
    }

    private val voice = GroupVoice(network.profile.value, if (audioBitrateBps == null) VoiceLevel.CLEAR else VoiceLevel.FLOOR)
    private val voiceSender = LiveKitVoiceSender()
    private val uplink = AudioFirstDegradationFsm(startMs = clock.monotonicMillis())
    private val upTracker = LinkMetricsTracker()
    private val downTracker = LinkMetricsTracker()
    private var said: List<Byte>? = null

    /** Somebody's link, or ours, carries no more than the smallest picture. */
    private var smallest = true

    /** The larger layers of our camera are held back, see [GroupVoice.alone]. */
    private var alone = false

    /**
     * Since when each video is there. One that has just begun would come in any size: the server can only go down to the
     * small layer once it has heard from it. A slow link waits for that.
     */
    private val videoSince = HashMap<String, Long>()
    private var waiting = false

    /** Pictures on the screen that there would be without a limit. */
    private var picturesToShow = 0
    private var saidAt = 0L

    /**
     * LiveKit publishes with packets of 20 ms, whose headers alone are too much for a slow link: a second of that waits in
     * line for several. The server's answer comes a moment after the track is published.
     */
    private fun tuneVoiceSoon() = scope.launch {
        repeat(TUNE_TRIES) {
            delay(TUNE_EVERY_MS)
            tuneVoice()
        }
    }

    private fun tuneVoice() {
        if (_state.value.phase != GroupCallPhase.CONNECTED) return
        val now = clock.monotonicMillis()
        val present = room.remoteParticipants.values.mapNotNull { it.identity?.value }
        voiceSender.apply(room, voice.level(present, now))
        if (smallest != voice.smallest(present, now) || voice.alone || alone) {
            smallest = voice.smallest(present, now)
            tuneVideo()
        }
        // Said again while it is little: whoever has joined since could not read it before our key arrived.
        val message = voice.message.toList()
        if (message == (said ?: GroupVoice.NO_LIMIT) && (message == GroupVoice.NO_LIMIT || now - saidAt < GroupVoice.REPEAT_MS)) return
        said = message
        saidAt = now
        send(GroupVoice.TOPIC, message.toByteArray())
    }

    private fun tuneVideo() {
        screenTrack?.applyLayers(screenPlan())
        (room.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack)
            ?.shrinkLowLayer(smallest, alone = voice.alone, wasAlone = alone)
        alone = voice.alone
    }

    private val unheardMicrophone = UnheardMicrophone()

    private suspend fun keepHeard(entries: List<StatsEntry>) {
        val local = room.localParticipant
        if (_state.value.phase != GroupCallPhase.CONNECTED || !local.isMicrophoneEnabled) return unheardMicrophone.reset()
        if (!unheardMicrophone.check(entries)) return
        val ignored = micTrack() ?: return
        SafeLogger.w(TAG) { "the server ignores the microphone: publishing it again" }
        try {
            local.unpublishTrack(ignored)
            val track = local.createAudioTrack()
            track.start()
            screenAudio?.let(track::setAudioBufferCallback)
            val options = AudioTrackPublishOptions(null, local.audioTrackPublishDefaults)
            if (local.publishAudioTrack(track, options)) tuneVoiceSoon() else track.stop()
            // Pressed while it was being published.
            if (micChosen == false) local.setMicrophoneEnabled(false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "microphone not published again" }
        }
        refresh()
    }

    private suspend fun onRoomEvent(event: RoomEvent) {
        when (event) {
            is RoomEvent.Reconnecting -> _state.update { it.copy(phase = GroupCallPhase.RECONNECTING) }
            is RoomEvent.Reconnected -> {
                _state.update { it.copy(phase = GroupCallPhase.CONNECTED) }
                applySubscriptions()
            }
            is RoomEvent.Disconnected -> {
                _state.update { it.copy(phase = GroupCallPhase.ENDED, dropped = event.reason !in MEANT_TO_END) }
                release()
                return
            }
            is RoomEvent.ParticipantConnected, is RoomEvent.ParticipantDisconnected -> {
                applySubscriptions()
                scope.launch { rekey() }
            }
            // LiveKit reports no track that is published while it is still connecting, and `connect` returns before it is
            // connected: look again then. It also ignores the quality of a video that has not arrived yet.
            is RoomEvent.Connected, is RoomEvent.TrackPublished, is RoomEvent.TrackUnpublished, is RoomEvent.TrackSubscribed ->
                applySubscriptions()
            // Also comes after a reconnect, which publishes everything again with LiveKit's own layers.
            is RoomEvent.LocalTrackSubscribed -> {
                tuneVideo()
            }
            is RoomEvent.ActiveSpeakersChanged ->
                _state.update { s -> s.copy(activeSpeakers = event.speakers.mapNotNull { it.identity?.value }.toImmutableList()) }
            is RoomEvent.DataReceived -> onData(event)
            is RoomEvent.TrackE2EEStateEvent -> SafeLogger.d(TAG) { "${event.participant::class.simpleName} encryption: ${event.state}" }
            else -> Unit
        }
        refresh()
        syncSpatial()
    }

    private fun onData(event: RoomEvent.DataReceived) {
        val from = event.participant?.identity?.value ?: return
        val topic = event.topic ?: return
        val plain = sealer.open(from, topic, event.data) ?: return
        if (topic == GroupVoice.TOPIC) {
            val before = voice.sendingSmall(clock.monotonicMillis())
            voice.onNeed(from, plain, clock.monotonicMillis())
            if (voice.sendingSmall(clock.monotonicMillis()) != before) applySubscriptions()
        } else if (topic == LinkPair.TOPIC) {
            val answer = linkPair.onPacket(from, plain, clock.monotonicNanos() / NANOS_PER_MS) { packets ->
                scope.launch { sendPair(packets, Participant.Identity(from)) }
            }
            if (answer != null) voice.onSpeed(answer)
        } else {
            _data.tryEmit(GroupDataMessage(from, topic, plain))
        }
    }

    private val rekeying = Mutex()
    private var rekeysAsked = 0
    private var rekeysDone = 0

    /** Who was sent the key in use. */
    private var sendKeyHolders = emptySet<String>()

    /**
     * Fresh local key for the current membership, sent to every remote member over Signal. One at a time: the key in use
     * must be the one that the most recent membership was sent. Whoever is listening already keeps hearing the previous
     * key until the new one had time to arrive.
     */
    private suspend fun rekey() {
        val asked = ++rekeysAsked
        rekeying.withLock {
            // Several people joining together share one key.
            if (rekeysDone >= asked) return
            rekeysDone = rekeysAsked
            sendNewKey()
        }
    }

    /**
     * The group can change while the room does not: whoever was removed from it must not be able to follow the call any
     * further, and a key that could not be sent is tried again.
     */
    private suspend fun checkKeyHolders() {
        if (rekeying.isLocked) return
        if (keyRecipients().toSet() != sendKeyHolders) rekey()
    }

    private suspend fun keyRecipients(): List<String> =
        room.remoteParticipants.values.mapNotNull { it.identity?.value }.filter { admits(it) }

    private suspend fun sendNewKey() {
        val key = keyRing.rotateLocal()
        val recipients = keyRecipients()
        if (recipients.isEmpty()) {
            // Nobody to send it to: use it at once, so that whoever held the previous key cannot follow on.
            sendKeyIndex = key.keyIndex
            sendKeyHolders = emptySet()
            return
        }
        try {
            keyDistributor.send(grant.callId, recipients, CallKeyEnvelope(grant.callId, key.keyIndex, key.material))
            SafeLogger.d(TAG) { "media key ${key.keyIndex} sent to ${recipients.size}" }
            if (recipients.any { it in sendKeyHolders }) delay(KEY_TRAVEL_MS)
            sendKeyIndex = key.keyIndex
            sendKeyHolders = recipients.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "group key distribution failed" }
        }
    }

    private fun applySubscriptions() {
        val remotes = room.remoteParticipants.values
        val videoPubs = ArrayList<Pair<VideoPublicationRef, RemoteTrackPublication>>()
        remotes.forEach { p ->
            val id = p.identity?.value ?: return@forEach
            p.trackPublications.values.filterIsInstance<RemoteTrackPublication>().forEach { pub ->
                if (pub.kind == Track.Kind.VIDEO) {
                    videoPubs += VideoPublicationRef(id, pub.sid, pub.source == Track.Source.SCREEN_SHARE) to pub
                } else if (!pub.subscribed) {
                    pub.setSubscribed(true)
                }
            }
        }
        val refs = videoPubs.map { it.first }
        val profile = network.profile.value
        picturesToShow = TileSubscriptionPlanner.plan(refs, visibleTiles, profile, audioOnlySaver).values.count { it.subscribed }
        val now = clock.monotonicMillis()
        val plan = TileSubscriptionPlanner.plan(
            refs,
            visibleTiles,
            profile,
            audioOnlySaver,
            most = voice.pictures,
            sendingSmall = voice.sendingSmall(now),
        )
        refs.forEach { videoSince.putIfAbsent(it.trackSid, now) }
        videoSince.keys.retainAll(refs.mapTo(HashSet()) { it.trackSid })
        waiting = false
        videoPubs.forEach { (ref, pub) ->
            val sub = plan[ref.trackSid] ?: return@forEach
            if (sub.subscribed && !pub.subscribed && !voice.roomy && now - (videoSince[ref.trackSid] ?: now) < SETTLE_MS) {
                waiting = true
                return@forEach
            }
            if (pub.subscribed != sub.subscribed) {
                // Said first: LiveKit begins with the largest, and going down from there takes until a key frame gets through.
                if (sub.subscribed) {
                    val size = if (ref.screenShare) null else sub.layerSize().let { (width, height) -> Track.Dimensions(width, height) }
                    LiveKitPublisher.askFor(room, pub.sid, sub.quality.toProto(), size)
                }
                pub.setSubscribed(sub.subscribed)
            }
            if (sub.subscribed) {
                pub.setVideoQuality(sub.quality.toLiveKit())
                // The later of the two wins; the size of a screen's layers is not the one the server was told.
                if (!ref.screenShare) pub.setVideoDimensions(sub.layerSize().let { (width, height) -> Track.Dimensions(width, height) })
            }
        }
    }

    private fun refresh() {
        val local = room.localParticipant
        // LiveKit is freeing what this reaches for once the room is lost, which it says first.
        if (room.state != Room.State.DISCONNECTED) room.e2eeManager?.useSenderKeyIndex(localParticipantId, sendKeyIndex)
        val members = buildList {
            add(local.snapshot(localParticipantId, localName, isLocal = true))
            room.remoteParticipants.values.take(GroupCallState.MAX_PARTICIPANTS - 1).forEach { p ->
                val id = p.identity?.value ?: return@forEach
                add(p.snapshot(id, p.name ?: "", isLocal = false))
            }
        }
        _state.update {
            it.copy(
                phase = if (it.phase == GroupCallPhase.CONNECTING && room.state == Room.State.CONNECTED) {
                    GroupCallPhase.CONNECTED
                } else {
                    it.phase
                },
                participants = members.toImmutableList(),
                micMuted = !local.isMicrophoneEnabled,
                cameraOn = cameraWanted,
                screenSharing = local.isScreenShareActive(),
            )
        }
    }

    private fun Participant.snapshot(id: String, name: String, isLocal: Boolean): GroupParticipant {
        val order = joinOrder.getOrPut(id) { joinOrder.size }
        val previous = _state.value.participants.firstOrNull { it.id == id }
        return GroupParticipant(
            id = id,
            displayName = name,
            isLocal = isLocal,
            audioLevel = audioLevel,
            speaking = isSpeaking,
            micOn = isMicrophoneEnabled,
            cameraOn = isCameraEnabled,
            screenSharing = isScreenShareActive(),
            cameraReady = hasPicture(Track.Source.CAMERA),
            screenReady = hasPicture(Track.Source.SCREEN_SHARE),
            handRaised = previous?.handRaised ?: false,
            joinOrder = order,
        )
    }

    /** Applies a raise-hand change received over data messages (Phase 154). */
    fun setHandRaised(participantId: String, raised: Boolean) = scope.launch {
        _state.update { s ->
            s.copy(participants = s.participants.map { if (it.id == participantId) it.copy(handRaised = raised) else it }.toImmutableList())
        }
    }

    private fun Participant.isScreenShareActive(): Boolean =
        trackPublications.values.any { it.source == Track.Source.SCREEN_SHARE && !it.muted }

    private fun Participant.hasPicture(source: Track.Source): Boolean =
        trackPublications.values.any { it.source == source && it.track != null }

    private fun TileQuality.toProto(): LivekitModels.VideoQuality = when (this) {
        TileQuality.LOW -> LivekitModels.VideoQuality.LOW
        TileQuality.MEDIUM -> LivekitModels.VideoQuality.MEDIUM
        TileQuality.HIGH -> LivekitModels.VideoQuality.HIGH
    }

    private fun TileQuality.toLiveKit(): VideoQuality = when (this) {
        TileQuality.LOW -> VideoQuality.LOW
        TileQuality.MEDIUM -> VideoQuality.MEDIUM
        TileQuality.HIGH -> VideoQuality.HIGH
    }

    /** `null` keeps LiveKit's default (all candidate types); otherwise relay candidates only. */
    private fun relayOnlyConfig(): PeerConnection.RTCConfiguration? {
        if (!relayOnly) return null
        // Servers given here replace the ones the room's server names.
        val servers = own?.relay.orEmpty().map { spec ->
            PeerConnection.IceServer.builder(spec.urls)
                .setUsername(spec.username.orEmpty())
                .setPassword(spec.password.orEmpty())
                .createIceServer()
        }
        return PeerConnection.RTCConfiguration(servers).apply { iceTransportsType = PeerConnection.IceTransportsType.RELAY }
    }

    private companion object {
        val MEANT_TO_END = setOf(
            DisconnectReason.CLIENT_INITIATED,
            DisconnectReason.DUPLICATE_IDENTITY,
            DisconnectReason.PARTICIPANT_REMOVED,
            DisconnectReason.ROOM_DELETED,
        )
        const val TAG = "GroupCall"

        const val SETTLE_MS = 3_000L
        const val STUCK_MS = 60_000L
        const val NANOS_PER_MS = 1_000_000.0
        const val VOICE_START_BPS = 20_000

        /** The smallest camera layer. The voice comes on top: it does not count in the estimate. */
        const val CAMERA_START_BPS = 30_000
        const val DATA_BUFFER = 64
        const val LEVEL_REFRESH_MS = 250L
        const val RTT_REFRESH_MS = 1_000L
        const val TUNE_EVERY_MS = 100L
        const val TUNE_TRIES = 30
        const val MEMBER_CHECK_MS = 5_000L
        const val SHARE_PROBLEM_MS = 6_000L

        /** How long a screen may be missing from the room before it is published again. */
        const val SHARE_GAP_SECONDS = 4

        /** A key took 1.2 s to arrive on two slow emulators. */
        const val KEY_TRAVEL_MS = 2_000L
    }
}
