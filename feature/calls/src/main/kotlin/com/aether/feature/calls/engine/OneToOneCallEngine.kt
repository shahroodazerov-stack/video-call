package com.aether.feature.calls.engine

import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.session.CallManager
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.session.CallUiState
import com.aether.core.webrtc.session.CallVideoTracks
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * The slice of the 1:1 calling engine the call screens drive. Production is [CallManagerEngine] over
 * [CallManager]; view-model tests substitute a fake so state mapping and the consent flow run without native code.
 */
interface OneToOneCallEngine {
    /** Current call, `null` when idle. */
    val state: StateFlow<CallUiState?>

    /** Local / remote video tracks of the current call (empty when idle or voice-only). */
    val videoTracks: Flow<CallVideoTracks>

    /** Non-control data-channel messages of the current call (Watch-Together). */
    val appData: Flow<ByteArray>

    fun startCall(peerUserId: ByteArray, video: Boolean)
    fun answer(callId: String, withVideo: Boolean)
    fun decline(callId: String)
    fun hangUp(callId: String)
    fun setMuted(muted: Boolean)
    fun selectAudioRoute(route: AudioRoute)
    fun flipCamera()
    fun setVideoEnabled(enabled: Boolean)
    fun setAudioOnlySaver(enabled: Boolean)
    fun requestVideoUpgrade()
    fun acceptVideoUpgrade()
    fun declineVideoUpgrade()
    fun downgradeToVoice()
    fun startScreenShare(request: ScreenShareRequest)
    fun stopScreenShare()

    /** Brings someone into the call, which goes on as a group call. */
    fun addPerson(userId: ByteArray)

    /** Sends a Watch-Together message over the call's E2EE data channel; false when no channel is open. */
    fun sendAppData(bytes: ByteArray): Boolean
}

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class CallManagerEngine @Inject constructor(private val manager: CallManager) : OneToOneCallEngine {
    override val state: StateFlow<CallUiState?> = manager.callState

    override val videoTracks: Flow<CallVideoTracks> =
        manager.activeCall.flatMapLatest { it?.videoTracks ?: flowOf(CallVideoTracks()) }

    override val appData: Flow<ByteArray> = manager.activeCall.flatMapLatest { it?.appData ?: emptyFlow() }

    private val active: CallSessionController? get() = manager.activeCall.value

    override fun startCall(peerUserId: ByteArray, video: Boolean) {
        manager.startCall(peerUserId, video)
    }

    override fun answer(callId: String, withVideo: Boolean) = manager.answer(callId, withVideo)

    override fun decline(callId: String) = manager.decline(callId)

    override fun hangUp(callId: String) = manager.hangUp(callId)

    override fun setMuted(muted: Boolean) {
        active?.setMuted(muted)
    }

    override fun selectAudioRoute(route: AudioRoute) = manager.selectAudioRoute(route)

    override fun flipCamera() {
        active?.flipCamera()
    }

    override fun setVideoEnabled(enabled: Boolean) {
        active?.setVideoEnabled(enabled)
    }

    override fun setAudioOnlySaver(enabled: Boolean) {
        active?.setAudioOnlySaver(enabled)
    }

    override fun requestVideoUpgrade() {
        active?.requestVideoUpgrade()
    }

    override fun acceptVideoUpgrade() {
        active?.acceptVideoUpgrade()
    }

    override fun declineVideoUpgrade() {
        active?.declineVideoUpgrade()
    }

    override fun downgradeToVoice() {
        active?.downgradeToVoice()
    }

    override fun startScreenShare(request: ScreenShareRequest) {
        manager.startScreenShare(request)
    }

    override fun stopScreenShare() = manager.stopScreenShare()

    override fun addPerson(userId: ByteArray) {
        manager.addPerson(userId)
    }

    override fun sendAppData(bytes: ByteArray): Boolean = active?.sendAppData(bytes) ?: false
}
