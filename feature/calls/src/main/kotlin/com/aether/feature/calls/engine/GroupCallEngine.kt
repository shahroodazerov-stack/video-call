package com.aether.feature.calls.engine

import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.FloatingReaction
import com.aether.core.webrtc.group.GroupCallManager
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.group.TileViewport
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.CallManager
import com.aether.feature.calls.ui.LiveKitTrackSource
import com.aether.feature.calls.ui.VideoSource
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * The slice of the SFU group-call engine (Phases 153–156) the group screen drives. Production is
 * [LiveKitGroupCallEngine] over [GroupCallManager]; screen and view-model tests substitute a fake.
 */
interface GroupCallEngine {
    /** The current call's state, `null` before the first one; an ended call stays as ENDED until the next. */
    val state: Flow<GroupCallState?>
    val reactions: Flow<ImmutableList<FloatingReaction>>
    val handRaised: Flow<Boolean>

    fun join(room: CallRoom, title: String, displayName: String, video: Boolean)

    /** Rings someone into the call; only the room of a call link takes in people from outside a group. */
    fun invite(userId: ByteArray)
    fun leave()
    fun setMicEnabled(enabled: Boolean)
    fun setCameraEnabled(enabled: Boolean)
    fun setAudioOnlySaver(enabled: Boolean)
    fun setVisibleTiles(tiles: List<TileViewport>)
    fun selectAudioRoute(route: AudioRoute)
    fun switchCamera()
    fun setSpatialAudio(enabled: Boolean)
    fun react(emoji: String)
    fun setHandRaised(raised: Boolean)
    fun startScreenShare(request: ScreenShareRequest)
    fun stopScreenShare()

    /** Frame source for a tile, `null` while the track is not subscribed (the tile shows the avatar). */
    fun videoSource(participantId: String, screenShare: Boolean): VideoSource?
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveKitGroupCallEngine @Inject constructor(
    private val manager: GroupCallManager,
    private val calls: CallManager,
) : GroupCallEngine {
    override val state: Flow<GroupCallState?> = manager.state

    override val reactions: Flow<ImmutableList<FloatingReaction>> =
        manager.active.flatMapLatest { it?.interactions?.reactions ?: flowOf(persistentListOf()) }

    override val handRaised: Flow<Boolean> = manager.active.flatMapLatest { it?.interactions?.handRaised ?: flowOf(false) }

    override fun join(room: CallRoom, title: String, displayName: String, video: Boolean) {
        if (manager.state.value?.isActive != true) calls.activeCall.value?.hangUp()
        manager.join(room, title, displayName, video)
    }

    override fun invite(userId: ByteArray) = manager.invite(userId)

    override fun leave() = manager.leave()

    override fun setMicEnabled(enabled: Boolean) {
        manager.active.value?.setMicEnabled(enabled)
    }

    override fun setCameraEnabled(enabled: Boolean) {
        manager.active.value?.setCameraEnabled(enabled)
    }

    override fun setAudioOnlySaver(enabled: Boolean) {
        manager.active.value?.setAudioOnlySaver(enabled)
    }

    override fun setVisibleTiles(tiles: List<TileViewport>) {
        manager.active.value?.setVisibleTiles(tiles)
    }

    override fun selectAudioRoute(route: AudioRoute) {
        manager.active.value?.selectAudioRoute(route)
    }

    override fun switchCamera() {
        manager.active.value?.switchCamera()
    }

    override fun setSpatialAudio(enabled: Boolean) {
        manager.active.value?.setSpatialAudio(enabled)
    }

    override fun react(emoji: String) {
        manager.active.value?.interactions?.react(emoji)
    }

    override fun setHandRaised(raised: Boolean) {
        manager.active.value?.interactions?.setHandRaised(raised)
    }

    override fun startScreenShare(request: ScreenShareRequest) {
        manager.active.value?.startScreenShare(request)
    }

    override fun stopScreenShare() {
        manager.active.value?.stopScreenShare()
    }

    override fun videoSource(participantId: String, screenShare: Boolean): VideoSource? =
        manager.active.value?.videoTrack(participantId, screenShare)?.let(::LiveKitTrackSource)
}
