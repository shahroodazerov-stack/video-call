package com.aether.feature.calls.testing

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.aether.core.common.toHex
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.captions.CaptionStatus
import com.aether.core.webrtc.captions.CaptionUiState
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.FloatingReaction
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.GroupParticipant
import com.aether.core.webrtc.group.TileViewport
import com.aether.core.webrtc.ptt.PttUiState
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState
import com.aether.core.webrtc.session.CallVideoTracks
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.feature.calls.engine.CallAudioFeatures
import com.aether.feature.calls.engine.CallContact
import com.aether.feature.calls.engine.CallHistorySource
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.engine.CallTargetResolver
import com.aether.feature.calls.engine.GroupCallEngine
import com.aether.feature.calls.engine.HeadphoneMonitor
import com.aether.feature.calls.engine.OneToOneCallEngine
import com.aether.feature.calls.engine.PushToTalkEngine
import com.aether.feature.calls.engine.PushToTalkRoom
import com.aether.feature.calls.ui.VideoSource
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update

val PeerId: ByteArray = ByteArray(16) { (it + 1).toByte() }
val SelfId: ByteArray = ByteArray(16) { (0x40 + it).toByte() }

fun callState(
    phase: CallPhase = CallPhase.CONNECTED,
    video: Boolean = false,
    direction: CallDirectionKind = CallDirectionKind.OUTGOING,
    connectedAt: Long? = 1_700_000_000_000L,
) = CallUiState(
    callId = "c0ffee",
    peer = CallPeer(PeerId, "Alex Rivera"),
    direction = direction,
    phase = phase,
    videoCall = video,
    localVideoEnabled = video,
    remoteVideoActive = video,
    audioRoute = AudioRoute.EARPIECE,
    availableAudioRoutes = persistentListOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
    connectedAtMillis = if (phase == CallPhase.CONNECTED) connectedAt else null,
)

/** Records every engine call; tests drive [state] and [appDataFlow]. */
class FakeOneToOneEngine : OneToOneCallEngine {
    override val state = MutableStateFlow<CallUiState?>(null)
    val videoTracksFlow = MutableStateFlow(CallVideoTracks())
    override val videoTracks: Flow<CallVideoTracks> = videoTracksFlow
    val appDataFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
    override val appData: Flow<ByteArray> = appDataFlow
    val calls = mutableListOf<String>()
    val sent = mutableListOf<ByteArray>()

    override fun addPerson(userId: ByteArray) {
        calls += "add:${userId.toHex()}"
    }

    override fun startCall(peerUserId: ByteArray, video: Boolean) {
        calls += "start:${peerUserId.toHex()}:$video"
        state.value = callState(CallPhase.CALLING, video = video)
    }

    override fun answer(callId: String, withVideo: Boolean) {
        calls += "answer:$callId:$withVideo"
    }

    override fun decline(callId: String) {
        calls += "decline:$callId"
    }

    override fun hangUp(callId: String) {
        calls += "hangUp:$callId"
    }

    override fun setMuted(muted: Boolean) {
        calls += "mute:$muted"
    }

    override fun selectAudioRoute(route: AudioRoute) {
        calls += "route:$route"
    }

    override fun flipCamera() {
        calls += "flip"
    }

    override fun setVideoEnabled(enabled: Boolean) {
        calls += "video:$enabled"
    }

    override fun setAudioOnlySaver(enabled: Boolean) {
        calls += "saver:$enabled"
    }

    override fun requestVideoUpgrade() {
        calls += "requestVideo"
    }

    override fun acceptVideoUpgrade() {
        calls += "acceptVideo"
    }

    override fun declineVideoUpgrade() {
        calls += "declineVideo"
    }

    override fun downgradeToVoice() {
        calls += "downgrade"
    }

    override fun startScreenShare(request: ScreenShareRequest) {
        calls += "share:${request.withSystemAudio}"
    }

    override fun stopScreenShare() {
        calls += "stopShare"
    }

    override fun sendAppData(bytes: ByteArray): Boolean {
        sent += bytes
        return true
    }
}

class FakeAudioFeatures(private val modelOffered: Boolean = true) : CallAudioFeatures {
    override val noiseMode = MutableStateFlow(NoiseSuppressionMode.STANDARD)
    override val captions = MutableStateFlow(CaptionUiState())
    var installs = 0

    override fun setNoiseMode(mode: NoiseSuppressionMode) {
        noiseMode.value = mode
    }

    override fun setCaptionsEnabled(enabled: Boolean) {
        captions.value = if (enabled) CaptionUiState(status = CaptionStatus.RUNNING) else CaptionUiState()
    }

    override fun installCaptionModel(): Boolean {
        if (!modelOffered) return false
        installs++
        captions.update { it.copy(status = CaptionStatus.DOWNLOADING, downloadProgress = 0f) }
        return true
    }
}

class FakeIdentity : LocalCallIdentity {
    override val userId: ByteArray = SelfId
    override val deviceId: Int = 1
}

fun member(
    id: String,
    name: String = id.uppercase(),
    local: Boolean = false,
    speaking: Boolean = false,
    level: Float = 0f,
    screen: Boolean = false,
    order: Int = 0,
) = GroupParticipant(
    id = id,
    displayName = name,
    isLocal = local,
    audioLevel = level,
    speaking = speaking,
    screenSharing = screen,
    joinOrder = order,
)

fun groupState(vararg members: GroupParticipant, phase: GroupCallPhase = GroupCallPhase.CONNECTED) =
    GroupCallState("aa", phase, members.toList().toImmutableList())

class FakeGroupEngine : GroupCallEngine {
    override fun selectAudioRoute(route: AudioRoute) {
        calls += "route:$route"
    }

    override fun switchCamera() {
        calls += "switchCamera"
    }

    val stateFlow = MutableStateFlow<GroupCallState?>(null)
    override val state: Flow<GroupCallState?> = stateFlow
    val reactionsFlow = MutableStateFlow<ImmutableList<FloatingReaction>>(persistentListOf())
    override val reactions: Flow<ImmutableList<FloatingReaction>> = reactionsFlow
    val handFlow = MutableStateFlow(false)
    override val handRaised: Flow<Boolean> = handFlow
    val calls = mutableListOf<String>()
    val visible = mutableListOf<List<TileViewport>>()

    override fun invite(userId: ByteArray) {
        calls += "invite:${userId.toHex()}"
    }

    override fun join(room: CallRoom, title: String, displayName: String, video: Boolean) {
        calls += "join:${room.id}:$displayName:$video"
    }

    override fun leave() {
        calls += "leave"
        stateFlow.update { it?.copy(phase = GroupCallPhase.ENDED) }
    }

    override fun setMicEnabled(enabled: Boolean) {
        calls += "mic:$enabled"
    }

    override fun setCameraEnabled(enabled: Boolean) {
        calls += "camera:$enabled"
    }

    override fun setAudioOnlySaver(enabled: Boolean) {
        calls += "saver:$enabled"
    }

    override fun setVisibleTiles(tiles: List<TileViewport>) {
        visible += tiles
    }

    override fun setSpatialAudio(enabled: Boolean) {
        calls += "spatial:$enabled"
        stateFlow.update { it?.copy(spatialAudio = enabled) }
    }

    override fun react(emoji: String) {
        calls += "react:$emoji"
    }

    override fun setHandRaised(raised: Boolean) {
        calls += "hand:$raised"
        handFlow.value = raised
    }

    override fun startScreenShare(request: ScreenShareRequest) {
        calls += "share"
    }

    override fun stopScreenShare() {
        calls += "stopShare"
    }

    override fun videoSource(participantId: String, screenShare: Boolean): VideoSource? = null
}

class FakeHeadphones(initial: Boolean = false) : HeadphoneMonitor {
    val connected = MutableStateFlow(initial)
    override fun headphonesConnected(): Flow<Boolean> = connected
}

class FakePttEngine : PushToTalkEngine {
    override val state = MutableStateFlow(PttUiState())
    val calls = mutableListOf<String>()

    override fun join(room: PushToTalkRoom) {
        calls += "join:${room.id.toHex()}"
        state.value = PttUiState(chatIdHex = room.id.toHex())
    }

    override fun press() {
        calls += "press"
    }

    override fun release() {
        calls += "release"
    }

    override fun leave() {
        calls += "leave"
    }
}

class FakeTargets(
    private val targets: Map<String, CallTarget> = emptyMap(),
    private val names: Map<String, String> = emptyMap(),
) : CallTargetResolver {
    override suspend fun resolve(chatId: String): CallTarget? = targets[chatId]

    override suspend fun pushToTalkRoom(chatId: String): PushToTalkRoom? = when (val t = targets[chatId]) {
        is CallTarget.Group -> PushToTalkRoom((t.room as CallRoom.Group).groupId, emptyList())
        is CallTarget.Direct -> PushToTalkRoom(t.peerUserId, listOf(t.peerUserId))
        null -> null
    }

    override suspend fun selfName(): String = "Me"

    override fun contacts(): Flow<ImmutableList<CallContact>> = flowOf(persistentListOf())

    override suspend fun participantName(participantId: String): String? = names[participantId]
}

/** In-memory history source over a fixed list. */
class FakeHistorySource(private val rows: List<CallLogWithPeer>, unread: Int = 0) : CallHistorySource {
    val unread = MutableStateFlow(unread)
    var markedRead = 0
    val calledBack = mutableListOf<CallLogEntity>()
    var onCallBack: () -> Unit = {}

    override fun all(): PagingSource<Int, CallLogWithPeer> = ListPagingSource(rows)
    override fun missed(): PagingSource<Int, CallLogWithPeer> = ListPagingSource(rows.filter { it.call.outcome.name == "MISSED" })
    override fun unreadMissedCount(): StateFlow<Int> = unread

    override suspend fun markAllRead(): Int {
        markedRead++
        unread.value = 0
        return 0
    }

    override suspend fun delete(entries: List<CallLogEntity>): Int = entries.size

    override fun callBack(entry: CallLogEntity): Boolean {
        calledBack += entry
        onCallBack()
        return entry.peerUserId != null
    }
}

class ListPagingSource<T : Any>(private val items: List<T>) : PagingSource<Int, T>() {
    override fun getRefreshKey(state: PagingState<Int, T>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val start = params.key ?: 0
        val end = minOf(items.size, start + params.loadSize)
        return LoadResult.Page(items.subList(start, end), null, if (end < items.size) end else null)
    }
}
