package com.aether.feature.calls.active

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.common.toHex
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.captions.CaptionStatus
import com.aether.core.webrtc.captions.CaptionUiState
import com.aether.core.webrtc.pip.CallPipSpec
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState
import com.aether.core.webrtc.session.CallVideoTracks
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.core.webrtc.watch.WatchEnvelope
import com.aether.core.webrtc.watch.WatchMessage
import com.aether.core.webrtc.watch.WatchPlayer
import com.aether.core.webrtc.watch.WatchTogetherSession
import com.aether.feature.calls.engine.CallAudioFeatures
import com.aether.feature.calls.engine.OneToOneCallEngine
import com.aether.feature.calls.watch.WatchMediaIds
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Floating live captions (Phase 157). */
@Immutable
data class CaptionsUiModel(
    val status: CaptionStatus = CaptionStatus.OFF,
    val lines: ImmutableList<String> = persistentListOf(),
    val downloadProgress: Float? = null,
) {
    val enabled: Boolean get() = status != CaptionStatus.OFF

    companion object {
        fun of(state: CaptionUiState) = CaptionsUiModel(state.status, state.lines, state.downloadProgress)
    }
}

/** Watch-Together panel (Phase 159): the video this member opened, and whether the peer started a session. */
@Immutable
data class WatchUiModel(
    val uri: String? = null,
    val mediaId: Long? = null,
    /** The peer is broadcasting a playback state but nothing is open here yet. */
    val peerStarted: Boolean = false,
    val unreadable: Boolean = false,
) {
    val open: Boolean get() = uri != null && mediaId != null
}

/** Everything the 1:1 call route renders; [call] is `null` until the engine reports the call. */
@Immutable
data class ActiveCallUiState(
    val call: CallScreenUiModel? = null,
    val captions: CaptionsUiModel = CaptionsUiModel(),
    val watch: WatchUiModel = WatchUiModel(),
    /** The call is over and its "Call ended" moment has been shown: leave the screen. */
    val finished: Boolean = false,
)

/**
 * 1:1 call screen state (Phases 149–152, 155, 157, 159). Keeps the last call on screen for [ENDED_LINGER_MS] after the
 * engine forgets it so the user sees why it ended, and ticks the elapsed timer once a second only while live.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ActiveCallViewModel @Inject constructor(
    private val engine: OneToOneCallEngine,
    private val audio: CallAudioFeatures,
    private val identity: LocalCallIdentity,
    private val mediaIds: WatchMediaIds,
    private val clock: Clock,
) : ViewModel() {
    private val shown = MutableStateFlow<CallUiState?>(null)
    private val finished = MutableStateFlow(false)
    private val watch = MutableStateFlow(WatchUiModel())
    private val remoteSize = MutableStateFlow(0 to 0)
    private var started = false
    private var lingerJob: Job? = null

    init {
        viewModelScope.launch { engine.state.collect(::onEngineState) }
        viewModelScope.launch { engine.appData.collect(::onAppData) }
        lingerJob = viewModelScope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (shown.value == null) finished.value = true
        }
    }

    private val ticker: Flow<Long> = shown.map { it?.phase }.distinctUntilChanged().flatMapLatest { phase ->
        if (phase == CallPhase.CONNECTED || phase == CallPhase.RECONNECTING || phase == CallPhase.ON_HOLD) {
            flow {
                while (true) {
                    emit(clock.nowMillis())
                    delay(TICK_MS)
                }
            }
        } else {
            flowOf(clock.nowMillis())
        }
    }

    val state: StateFlow<ActiveCallUiState> = combine(
        combine(shown, ticker, audio.noiseMode) { call, now, noise -> call?.let { CallScreenMapper.map(it, now, noise) } },
        audio.captions,
        watch,
        finished,
    ) { call, captions, watchModel, done ->
        ActiveCallUiState(call, CaptionsUiModel.of(captions), watchModel, done)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ActiveCallUiState())

    /** System PiP parameters for the call Activity (Phase 152), `null` when PiP is not offered. */
    val pipSpec: StateFlow<CallPipSpec?> = combine(engine.state, remoteSize) { call, (w, h) -> CallPipSpec.of(call, w, h) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    val videoTracks: Flow<CallVideoTracks> = engine.videoTracks

    /** Watch-Together traffic from the peer, tagged with the peer's id (both ends use account ids as tie-break keys). */
    private val peerHex: Flow<String> = shown.filterNotNull().map { it.peer.userId.toHex() }.distinctUntilChanged()
    private val watchIncoming: Flow<WatchEnvelope> = combine(peerHex, engine.appData) {
            peer,
            bytes,
        ->
        WatchEnvelope(peer, bytes)
    }

    /** Places the outgoing call once per screen (StartCall route); repeated calls after rotation are ignored. */
    fun startOutgoing(peerUserId: ByteArray, video: Boolean) {
        if (started) return
        started = true
        engine.startCall(peerUserId, video)
    }

    fun toggleMute() = current { engine.setMuted(!it.micMuted) }
    fun selectRoute(route: AudioRoute) = engine.selectAudioRoute(route)
    fun flipCamera() = engine.flipCamera()
    fun toggleVideo() = current { engine.setVideoEnabled(!(it.videoCall && it.localVideoEnabled)) }
    fun toggleSaver() = current { engine.setAudioOnlySaver(!it.audioOnlySaver) }
    fun hangUp() = current { engine.hangUp(it.callId) }
    fun answer(withVideo: Boolean) = current { engine.answer(it.callId, withVideo) }
    fun decline() = current { engine.decline(it.callId) }
    fun acceptVideo() = engine.acceptVideoUpgrade()
    fun declineVideo() = engine.declineVideoUpgrade()
    fun setNoiseMode(mode: NoiseSuppressionMode) = audio.setNoiseMode(mode)
    fun toggleCaptions() = audio.setCaptionsEnabled(!state.value.captions.enabled)
    fun installCaptionModel() = audio.installCaptionModel()
    fun startScreenShare(request: ScreenShareRequest) = engine.startScreenShare(request)
    fun addPerson(userId: ByteArray) = engine.addPerson(userId)

    fun stopScreenShare() = engine.stopScreenShare()

    fun onRemoteResolution(width: Int, height: Int) {
        remoteSize.value = width to height
    }

    /** The user picked a local video for Watch-Together; identifies it by content off the main thread. */
    fun openWatchMedia(uri: Uri) {
        viewModelScope.launch {
            val id = mediaIds.mediaId(uri)
            watch.update {
                if (id == null) it.copy(unreadable = true) else WatchUiModel(uri = uri.toString(), mediaId = id)
            }
        }
    }

    fun closeWatch() {
        watch.value = WatchUiModel()
    }

    /** A Watch-Together session over this call's data channel, driving [player] from [scope] (main thread). */
    fun watchSession(scope: CoroutineScope, mediaId: Long, player: WatchPlayer): WatchTogetherSession = WatchTogetherSession(
        scope = scope,
        clock = clock,
        localId = identity.userId.toHex(),
        mediaId = mediaId,
        player = player,
        incoming = watchIncoming,
        send = { engine.sendAppData(it) },
    )

    override fun onCleared() {
        if (state.value.captions.enabled) audio.setCaptionsEnabled(false)
    }

    private fun onEngineState(call: CallUiState?) {
        if (call != null) {
            lingerJob?.cancel()
            shown.value = call
            if (call.phase == CallPhase.ENDED) lingerThenFinish()
            return
        }
        val last = shown.value ?: return
        if (last.phase != CallPhase.ENDED) {
            shown.value = last.copy(phase = CallPhase.ENDED, endReason = last.endReason ?: CallEndReason.HANGUP_REMOTE)
        }
        lingerThenFinish()
    }

    private fun lingerThenFinish() {
        if (lingerJob?.isActive == true) return
        lingerJob = viewModelScope.launch {
            delay(ENDED_LINGER_MS)
            finished.value = true
        }
    }

    private fun onAppData(bytes: ByteArray) {
        if (WatchMessage.decode(bytes) !is WatchMessage.State) return
        watch.update { if (it.open || it.peerStarted) it else it.copy(peerStarted = true) }
    }

    private inline fun current(block: (CallUiState) -> Unit) {
        shown.value?.takeIf { it.phase != CallPhase.ENDED }?.let(block)
    }

    companion object {
        const val ENDED_LINGER_MS = 1_500L
        const val IDLE_TIMEOUT_MS = 5_000L
        private const val TICK_MS = 1_000L
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}
