package com.aether.core.webrtc.group

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.toHex
import com.aether.core.webrtc.audio.ns.NoiseSuppressionController
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.notification.CallActionHandler
import com.aether.core.webrtc.notification.CallForegroundController
import com.aether.core.webrtc.notification.CallNotificationKind
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.session.LocalCallIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the (single) active group call; `:feature:calls` observes [state] and drives the room through [active]. The call
 * runs in the foreground service, so the system keeps its microphone and its process while the app is in the background.
 */
@Singleton
class GroupCallManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tokens: GroupCallTokenProvider,
    private val identity: LocalCallIdentity,
    private val keyDistributor: CallKeyDistributor,
    private val network: CallNetworkSignals,
    private val noiseSuppression: NoiseSuppressionController,
    private val privacy: CallPrivacyPolicy,
    private val dispatchers: AetherDispatchers,
    private val clock: Clock,
    private val audioTaps: CallAudioTaps,
    private val foreground: CallForegroundController,
) : CallActionHandler {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val _active = MutableStateFlow<LiveKitGroupCall?>(null)
    val active: StateFlow<LiveKitGroupCall?> = _active.asStateFlow()
    private val _state = MutableStateFlow<GroupCallState?>(null)

    /** From the moment of joining, before the room exists; the last call stays here as ENDED. */
    val state: StateFlow<GroupCallState?> = _state.asStateFlow()
    private var session: Job? = null

    /** Joins the group's call. While a call is active this returns to it instead. */
    @Synchronized
    fun join(groupId: ByteArray, title: String, displayName: String, video: Boolean) {
        if (_state.value?.isActive == true) return
        val joining = GroupCallState(groupId.toHex(), GroupCallPhase.CONNECTING, title = title, cameraOn = video)
        _state.value = joining
        val previous = session
        session = scope.launch {
            // The last call may still be giving back its place, which is the same one when the group is.
            previous?.join()
            run(groupId, joining, displayName, video)
        }
    }

    @Synchronized
    fun leave() {
        _state.update { it?.copy(phase = GroupCallPhase.ENDED) }
        session?.cancel()
    }

    private suspend fun run(groupId: ByteArray, joining: GroupCallState, displayName: String, video: Boolean) {
        showNotification(joining)
        var last = joining
        try {
            val call = room(groupId, tokens.grant(groupId, video), displayName)
            _active.value = call
            call.connect(video)
            call.state.onEach { now ->
                val connectedAt = last.connectedAtMillis ?: clock.nowMillis().takeIf { now.phase == GroupCallPhase.CONNECTED }
                val next = now.copy(title = joining.title, connectedAtMillis = connectedAt)
                if (next.isActive && next.notification() != last.notification()) showNotification(next)
                last = next
                // leave() may already have ended it.
                _state.update { if (it?.isActive == true) next else it }
            }.first { !it.isActive }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "group call admission failed" }
            last = last.copy(error = "Couldn't join the call")
        } finally {
            _active.value?.leave()
            _active.value = null
            foreground.stop(joining.groupIdHex)
            withContext(NonCancellable) { release(groupId) }
        }
        _state.value = last.copy(phase = GroupCallPhase.ENDED)
    }

    private suspend fun room(groupId: ByteArray, grant: GroupCallGrant, displayName: String) = LiveKitGroupCall(
        context = context,
        groupIdHex = groupId.toHex(),
        grant = grant,
        localParticipantId = CallSessionController.participantId(identity.userId, identity.deviceId),
        localName = displayName,
        keyDistributor = keyDistributor,
        network = network,
        noiseSuppression = noiseSuppression,
        relayOnly = privacy.relayOnly(),
        clock = clock,
        audioTaps = audioTaps,
        dispatcher = dispatchers.default.limitedParallelism(1),
    )

    private suspend fun release(groupId: ByteArray) {
        try {
            withTimeoutOrNull(RELEASE_TIMEOUT_MS) { tokens.release(groupId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The gateway takes the place back by itself once the device is gone from the room.
            SafeLogger.w(TAG, e) { "group call place not given back" }
        }
    }

    private fun showNotification(state: GroupCallState) {
        try {
            foreground.show(state.notification())
        } catch (e: IllegalStateException) {
            SafeLogger.w(TAG, e) { "group call goes on without its notification" }
        }
    }

    private fun GroupCallState.notification() = CallNotificationModel(
        callId = groupIdHex,
        peerName = title,
        kind = CallNotificationKind.ONGOING,
        video = cameraOn,
        connectedAtMillis = connectedAtMillis,
        muted = micMuted,
    )

    override fun decline(callId: String) = hangUp(callId)

    override fun hangUp(callId: String) {
        if (current(callId) != null) leave()
    }

    override fun toggleMute(callId: String) {
        current(callId)?.let { _active.value?.setMicEnabled(it.micMuted) }
    }

    private fun current(callId: String): GroupCallState? = _state.value?.takeIf { it.isActive && it.groupIdHex == callId }

    private companion object {
        const val TAG = "GroupCallManager"
        const val RELEASE_TIMEOUT_MS = 5_000L
    }
}
