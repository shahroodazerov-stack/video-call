package com.aether.feature.calls.group

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.FloatingReaction
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.GroupParticipant
import com.aether.core.webrtc.group.layout.GroupLayout
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.core.webrtc.group.layout.GroupLayoutPlanner
import com.aether.core.webrtc.group.layout.SpeakerRanker
import com.aether.core.webrtc.pip.CallPipSpec
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.ScreenShareProblem
import com.aether.feature.calls.active.CaptionsUiModel
import com.aether.feature.calls.engine.CallAudioFeatures
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.engine.GroupCallEngine
import com.aether.feature.calls.engine.HeadphoneMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One tile on the call surface, in pixels relative to it (planner geometry, Phase 154). */
@Immutable
data class GroupTileUi(
    val id: String,
    val name: String,
    val isLocal: Boolean,
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** Audio-level glow ring 0–1 ([GroupLayoutPlanner.glow]). */
    val glow: Float = 0f,
    val micOn: Boolean = true,
    val cameraOn: Boolean = false,
    val handRaised: Boolean = false,
    val screenShare: Boolean = false,
    /** The picture is here: a tile drawn before it arrived has to be drawn again. */
    val videoReady: Boolean = false,
    val pinned: Boolean = false,
)

@Immutable
data class ReactionUi(val id: Long, val emoji: String, val name: String)

@Immutable
data class GroupCallUiModel(
    val phase: GroupCallPhase = GroupCallPhase.CONNECTING,
    val title: String = "",
    val mode: GroupLayoutMode = GroupLayoutMode.GRID,
    val tiles: ImmutableList<GroupTileUi> = persistentListOf(),
    val filmstrip: ImmutableList<GroupTileUi> = persistentListOf(),
    val page: Int = 0,
    val pageCount: Int = 1,
    val participantCount: Int = 0,
    val micMuted: Boolean = false,
    val cameraOn: Boolean = false,
    val frontCamera: Boolean = true,
    val audioRoute: AudioRoute? = null,
    val audioRoutes: ImmutableList<AudioRoute> = persistentListOf(),
    val screenSharing: Boolean = false,
    val screenShareProblem: ScreenShareProblem? = null,
    val spatialAudio: Boolean = false,
    /** Headphones are connected, so the spatial toggle is offered (Phase 156). */
    val spatialAvailable: Boolean = false,
    val handRaised: Boolean = false,
    val reactions: ImmutableList<ReactionUi> = persistentListOf(),
    /** Display name of whoever presents their screen, if anyone. */
    val presenter: String? = null,
    val captions: CaptionsUiModel = CaptionsUiModel(),
    val audioOnlySaver: Boolean = false,
    /** The room could not be joined. */
    val failed: Boolean = false,
    /** People from outside can be asked into this call. */
    val canInvite: Boolean = false,
)

/** Layout choices the user makes on the group screen. */
private data class LayoutPrefs(val mode: GroupLayoutMode, val pinned: String?, val page: Int, val widthPx: Int, val heightPx: Int)

/**
 * Group call screen state (Phases 153–157): ranks members with [SpeakerRanker], lays them out with
 * [GroupLayoutPlanner] (grid pages, spotlight, filmstrip), and subscribes video only for the tiles on screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class GroupCallViewModel @Inject constructor(
    private val engine: GroupCallEngine,
    private val audio: CallAudioFeatures,
    headphones: HeadphoneMonitor,
    private val clock: Clock,
) : ViewModel() {
    private val ranker = SpeakerRanker()
    private val prefs = MutableStateFlow(LayoutPrefs(GroupLayoutMode.GRID, null, 0, 0, 0))
    private val title = MutableStateFlow("")
    private val saver = MutableStateFlow(false)
    private val joined = MutableStateFlow(false)
    private var filmstripTilePx = DEFAULT_FILMSTRIP_PX
    private var lastViewports: Any? = null
    private val headphonesConnected = headphones.headphonesConnected()
        .onEach { connected -> if (!connected) engine.setSpatialAudio(false) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val state: StateFlow<GroupCallUiModel> = combine(
        // Until this screen joined, an ended call is the one before.
        engine.state.map { call -> call?.takeIf { it.isActive || joined.value } },
        prefs,
        combine(engine.reactions, engine.handRaised, headphonesConnected, ::Triple),
        combine(title, saver, audio.captions) { t, s, c -> Triple(t, s, CaptionsUiModel.of(c)) },
    ) { call, layout, (reactions, hand, spatialOk), (name, saverOn, captions) ->
        build(call, layout, reactions, hand, spatialOk, name, saverOn, captions)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), GroupCallUiModel())

    /** System PiP parameters while the group call has video, `null` when PiP is not offered. */
    val pipSpec: StateFlow<CallPipSpec?> = engine.state.map { call ->
        call?.let {
            CallPipSpec.ofGroup(
                roomId = it.roomId,
                connected = it.phase == GroupCallPhase.CONNECTED || it.phase == GroupCallPhase.RECONNECTING,
                video = it.cameraOn || it.participants.any { p -> p.cameraOn || p.screenSharing },
                micMuted = it.micMuted,
            )
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /** The room ended (or was never admitted) after we asked to join: leave the screen. */
    val finished: StateFlow<Boolean> = joined.flatMapLatest { asked ->
        if (!asked) return@flatMapLatest flowOf(false)
        engine.state.map { call ->
            val ended = call?.isActive != true
            // Long enough to read why.
            if (ended && call?.error != null) delay(FAILURE_NOTICE_MS)
            ended
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    fun join(target: CallTarget.Group, video: Boolean) {
        if (joined.value) return
        title.value = target.title
        engine.join(target.room, target.title, target.selfName, video)
        // Last: from here on a call that is not active means the screen is done.
        joined.value = true
    }

    fun onSurfaceSize(widthPx: Int, heightPx: Int, filmstripPx: Int) {
        filmstripTilePx = filmstripPx
        prefs.value = prefs.value.copy(widthPx = widthPx, heightPx = heightPx)
    }

    fun setMode(mode: GroupLayoutMode) {
        prefs.value = prefs.value.copy(mode = mode, page = 0)
    }

    fun togglePin(participantId: String) {
        val current = prefs.value
        prefs.value = current.copy(pinned = if (current.pinned == participantId) null else participantId)
    }

    fun showPage(page: Int) {
        prefs.value = prefs.value.copy(page = page.coerceAtLeast(0))
    }

    fun toggleMic() = engine.setMicEnabled(state.value.micMuted)
    fun toggleCamera() = engine.setCameraEnabled(!state.value.cameraOn)
    fun selectRoute(route: AudioRoute) = engine.selectAudioRoute(route)
    fun flipCamera() = engine.switchCamera()

    fun toggleSaver() {
        saver.value = !saver.value
        engine.setAudioOnlySaver(saver.value)
    }

    fun toggleSpatial() {
        if (!headphonesConnected.value) return
        engine.setSpatialAudio(!state.value.spatialAudio)
    }

    fun toggleHand() = engine.setHandRaised(!state.value.handRaised)
    fun react(emoji: String) = engine.react(emoji)
    fun toggleCaptions() = audio.setCaptionsEnabled(!state.value.captions.enabled)
    fun installCaptionModel() = audio.installCaptionModel()
    fun startScreenShare(request: ScreenShareRequest) = engine.startScreenShare(request)
    fun stopScreenShare() = engine.stopScreenShare()
    fun videoSource(participantId: String, screenShare: Boolean) = engine.videoSource(participantId, screenShare)

    fun invite(userId: ByteArray) = engine.invite(userId)

    fun leave() {
        engine.leave()
        if (state.value.captions.enabled) audio.setCaptionsEnabled(false)
    }

    override fun onCleared() {
        if (state.value.captions.enabled) audio.setCaptionsEnabled(false)
    }

    @Suppress("LongParameterList")
    private fun build(
        call: GroupCallState?,
        layoutPrefs: LayoutPrefs,
        reactions: ImmutableList<FloatingReaction>,
        handRaised: Boolean,
        spatialAvailable: Boolean,
        name: String,
        saverOn: Boolean,
        captions: CaptionsUiModel,
    ): GroupCallUiModel {
        if (call == null) return GroupCallUiModel(title = name, captions = captions, spatialAvailable = spatialAvailable)
        val members = call.participants.associateBy { it.id }
        val ordered = ranker.update(call.participants, layoutPrefs.pinned, clock.nowMillis())
        val presenter = call.participants.firstOrNull { it.screenSharing && !it.isLocal }
        val layout = GroupLayoutPlanner.layout(
            orderedIds = ordered,
            mode = layoutPrefs.mode,
            widthPx = layoutPrefs.widthPx.coerceAtLeast(1),
            heightPx = layoutPrefs.heightPx.coerceAtLeast(1),
            page = layoutPrefs.page,
            screenShareId = presenter?.id,
        )
        publishViewports(layout, layoutPrefs)
        return GroupCallUiModel(
            phase = call.phase,
            title = name,
            mode = layout.mode,
            tiles = layout.tiles.mapNotNull { rect ->
                members[rect.participantId]?.let {
                    tile(it, layoutPrefs.pinned).copy(
                        x = rect.x,
                        y = rect.y,
                        width = rect.width,
                        height = rect.height,
                        screenShare = rect.screenShare,
                        videoReady = if (rect.screenShare) it.screenReady else it.cameraReady,
                    )
                }
            }.toImmutableList(),
            filmstrip = layout.filmstrip.mapNotNull { id -> members[id]?.let { tile(it, layoutPrefs.pinned) } }.toImmutableList(),
            page = layout.page,
            pageCount = layout.pageCount,
            participantCount = call.participants.size,
            micMuted = call.micMuted,
            cameraOn = call.cameraOn,
            frontCamera = call.frontCamera,
            audioRoute = call.audioRoute,
            audioRoutes = call.audioRoutes,
            screenSharing = call.screenSharing,
            screenShareProblem = call.screenShareProblem,
            spatialAudio = call.spatialAudio,
            spatialAvailable = spatialAvailable,
            handRaised = handRaised,
            reactions = reactions.map { r -> ReactionUi(r.id, r.emoji, members[r.participantId]?.displayName.orEmpty()) }.toImmutableList(),
            presenter = presenter?.displayName,
            captions = captions,
            audioOnlySaver = saverOn,
            failed = call.error != null,
            canInvite = call.room is CallRoom.Link && call.phase == GroupCallPhase.CONNECTED,
        )
    }

    private fun tile(p: GroupParticipant, pinned: String?) = GroupTileUi(
        id = p.id,
        name = p.displayName,
        isLocal = p.isLocal,
        glow = GroupLayoutPlanner.glow(p.audioLevel, p.speaking),
        micOn = p.micOn,
        cameraOn = p.cameraOn,
        handRaised = p.handRaised,
        videoReady = p.cameraReady,
        pinned = p.id == pinned,
    )

    /** Tells the SFU which tiles are visible (and how big), only when that set changes. */
    private fun publishViewports(layout: GroupLayout, layoutPrefs: LayoutPrefs) {
        if (layoutPrefs.widthPx <= 0 || layoutPrefs.heightPx <= 0) return
        val viewports = layout.viewports(filmstripTilePx)
        if (viewports == lastViewports) return
        lastViewports = viewports
        viewModelScope.launch { engine.setVisibleTiles(viewports) }
    }

    private companion object {
        const val FAILURE_NOTICE_MS = 2_000L
        const val STOP_TIMEOUT_MS = 5_000L
        const val DEFAULT_FILMSTRIP_PX = 240
    }
}
