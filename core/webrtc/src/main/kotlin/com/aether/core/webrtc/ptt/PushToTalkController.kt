package com.aether.core.webrtc.ptt

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.toHex
import com.aether.core.webrtc.audio.ns.NoiseSuppressionController
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.group.CallRoom
import com.aether.core.webrtc.group.GroupCallInfo
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallTokenProvider
import com.aether.core.webrtc.group.LiveKitGroupCall
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.session.LocalCallIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PttUiState(
    val chatIdHex: String? = null,
    val connected: Boolean = false,
    /** Display id of whoever is talking (`null` = free). */
    val talkerId: String? = null,
    val localTalking: Boolean = false,
    /** Last press was refused because someone else holds the floor. */
    val busy: Boolean = false,
    val talkStartedAtMillis: Long? = null,
)

/**
 * Walkie-talkie channels (Phase 158): an audio-only E2EE LiveKit room per chat with the microphone published at
 * 8 kbps Opus (DTX on, RED off) and muted until the user holds the button; [FloorControl] arbitrates who talks.
 * Listeners subscribe to audio automatically, so speech plays the moment the talker's first packet arrives.
 */
@Singleton
class PushToTalkController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tokens: GroupCallTokenProvider,
    private val identity: LocalCallIdentity,
    private val keyDistributor: CallKeyDistributor,
    private val network: CallNetworkSignals,
    private val noiseSuppression: NoiseSuppressionController,
    private val privacy: CallPrivacyPolicy,
    private val audioTaps: CallAudioTaps,
    private val dispatchers: AetherDispatchers,
    private val clock: Clock,
) {
    private val worker = dispatchers.default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val _state = MutableStateFlow(PttUiState())
    val state: StateFlow<PttUiState> = _state.asStateFlow()
    private var room: LiveKitGroupCall? = null
    private var floor: FloorControl? = null
    private var jobs: List<Job> = emptyList()

    /** [members] are the account ids of the chat's members: nobody else in the room gets this device's media key. */
    fun join(chatId: ByteArray, members: List<ByteArray>) = scope.launch {
        leaveNow()
        if (!privacy.callsAllowed) return@launch
        val localId = CallSessionController.participantId(identity.userId, identity.deviceId)
        val grant = try {
            tokens.grant(CallRoom.Group(chatId), video = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "PTT admission failed" }
            return@launch
        }
        val call = LiveKitGroupCall(
            context = context,
            roomId = chatId.toHex(),
            grant = grant,
            localParticipantId = localId,
            localName = "",
            keyDistributor = keyDistributor,
            network = network,
            noiseSuppression = noiseSuppression,
            relayOnly = privacy.relayOnly(),
            clock = clock,
            audioTaps = audioTaps,
            dispatcher = dispatchers.default.limitedParallelism(1),
            audioBitrateBps = PTT_BITRATE_BPS,
            admits = GroupCallInfo(title = "", selfName = "", members)::admits,
            own = privacy.ownRoom(grant.callId),
        )
        val control = FloorControl(localId)
        room = call
        floor = control
        _state.value = PttUiState(chatIdHex = chatId.toHex())
        call.connect(video = false, micEnabled = false)
        jobs = listOf(
            scope.launch {
                call.dataMessages.collect { message ->
                    if (message.topic != FloorMessage.TOPIC) return@collect
                    val decoded = FloorMessage.decode(message.payload) ?: return@collect
                    apply(control.onMessage(message.fromParticipantId, decoded, clock.nowMillis()))
                }
            },
            scope.launch {
                call.state.collect { s -> _state.value = _state.value.copy(connected = s.phase == GroupCallPhase.CONNECTED) }
            },
            scope.launch {
                while (true) {
                    delay(TICK_MS)
                    apply(control.tick(clock.nowMillis()))
                }
            },
        )
    }

    /** Button down. */
    fun press() = scope.launch {
        val control = floor ?: return@launch
        val effect = control.press(clock.nowMillis())
        _state.value = _state.value.copy(busy = effect.denied)
        apply(effect)
    }

    /** Button up. */
    fun release() = scope.launch { floor?.let { apply(it.release(clock.nowMillis())) } }

    fun leave() = scope.launch { leaveNow() }

    private fun leaveNow() {
        floor?.let { apply(it.release(clock.nowMillis())) }
        jobs.forEach(Job::cancel)
        jobs = emptyList()
        room?.leave()
        room = null
        floor = null
        _state.value = PttUiState()
    }

    private fun apply(effect: FloorEffect) {
        val call = room ?: return
        effect.send?.let { call.send(FloorMessage.TOPIC, FloorMessage.encode(it)) }
        effect.transmit?.let { call.setMicEnabled(it) }
        val floorState = floor?.state ?: return
        val localTalking = floorState.holder != null && floorState.heldBy(localIdOrEmpty())
        _state.value = _state.value.copy(
            talkerId = floorState.holder,
            localTalking = localTalking,
            talkStartedAtMillis = if (floorState.holder != null) floorState.sinceMillis else null,
        )
    }

    private fun localIdOrEmpty(): String = CallSessionController.participantId(identity.userId, identity.deviceId)

    private companion object {
        const val TAG = "PushToTalk"
        const val PTT_BITRATE_BPS = 8_000
        const val TICK_MS = 250L
    }
}
