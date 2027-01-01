package com.aether.core.webrtc.group

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.hexToBytes
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.webrtc.audio.ns.NoiseSuppressionController
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.notification.CallActionHandler
import com.aether.core.webrtc.notification.CallForegroundController
import com.aether.core.webrtc.notification.CallNotificationKind
import com.aether.core.webrtc.notification.CallNotificationModel
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.screenshare.SharedScreen
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallLifecycleListener
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallPeerResolver
import com.aether.core.webrtc.session.CallQualitySummary
import com.aether.core.webrtc.session.CallSessionController
import com.aether.core.webrtc.session.EndedCall
import com.aether.core.webrtc.session.LocalCallIdentity
import com.google.protobuf.ByteString
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
    private val directory: GroupCallDirectory,
    private val ringer: GroupCallRinger,
    private val peers: CallPeerResolver,
    private val listeners: Set<@JvmSuppressWildcards CallLifecycleListener>,
) : GroupCalls, CallActionHandler {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val _active = MutableStateFlow<LiveKitGroupCall?>(null)
    val active: StateFlow<LiveKitGroupCall?> = _active.asStateFlow()
    private val _state = MutableStateFlow<GroupCallState?>(null)

    /** From the moment of joining, before the room exists; the last call stays here as ENDED. */
    override val state: StateFlow<GroupCallState?> = _state.asStateFlow()
    private var session: Job? = null

    /** Whoever was rung for the active call. */
    private val rung = CopyOnWriteArrayList<GroupCallRinger.Ringing>()

    @Synchronized
    override fun join(room: CallRoom, title: String, displayName: String, video: Boolean, micOn: Boolean) {
        if (!privacy.callsAllowed || _state.value?.isActive == true) return
        val joining =
            GroupCallState(room.id, GroupCallPhase.CONNECTING, title = title, room = room, cameraOn = video, micMuted = !micOn)
        _state.value = joining
        // At once: the service of a 1:1 call that moves here keeps running, which the background could not start again.
        showNotification(joining)
        val previous = session
        session = scope.launch {
            // The last call may still be giving back its place, which is the same one when the group is.
            previous?.join()
            run(room, joining, displayName, video)
        }
    }

    override suspend fun newRoom(video: Boolean): CallRoom.Link = CallRoom.Link(tokens.newLink(video))

    override fun invite(userId: ByteArray) {
        val call = _state.value?.takeIf { it.isActive } ?: return
        val link = (call.room as? CallRoom.Link)?.link ?: return
        scope.launch { rung += ringer.ring(listOf(userId), call.cameraOn) { setRoom(link.encoded()) } }
    }

    @Synchronized
    override fun leave() {
        _state.update { it?.copy(phase = GroupCallPhase.ENDED) }
        session?.cancel()
    }

    /** What one call keeps across the rooms it has to join: more than one when the network lets go of the first. */
    private class Attendance(var last: GroupCallState) {
        var grant: GroupCallGrant? = null
        // Set on connecting: whoever finds the room empty starts the call.
        var startedHere: Boolean? = null
        var ringing: Job? = null
        var met = false
        var rejoining = false

        /** Whether the latest try got into the room. */
        var reached = false

        /** A lost room, or a failed try to get back into it, does not end the call. */
        fun isLost(now: GroupCallState): Boolean =
            !now.isActive && (last.connectedAtMillis != null || now.connectedAtMillis != null) &&
                (now.dropped || rejoining && now.error != null)
    }

    private suspend fun run(room: CallRoom, joining: GroupCallState, displayName: String, video: Boolean) {
        // Again: the call before this one, if it was in the same room, has just taken it away.
        showNotification(joining)
        val call = Attendance(joining)
        val startedAt = clock.nowMillis()
        var tries = 0
        try {
            while (attend(call, room, joining, displayName, video)) {
                // For as long as it takes: only the user ends a call that has lost its network.
                if (call.reached || !call.rejoining) tries = 0
                call.rejoining = true
                leaveRoom(call)
                delay(REJOIN_PAUSES_MS[tries++.coerceAtMost(REJOIN_PAUSES_MS.lastIndex)])
            }
        } finally {
            _active.value?.leave()
            _active.value = null
            closeScreen()
            foreground.stop(joining.roomId)
            call.ringing?.cancel()
            val last = call.last
            val alone = last.connectedAtMillis == null || last.participants.none { !it.isLocal }
            withContext(NonCancellable) {
                call.grant?.let { release(it) }
                if (alone) withTimeoutOrNull(RELEASE_TIMEOUT_MS) { ringer.cancel(rung) }
                rung.clear()
                log(last, startedAt, call.startedHere == true, call.met)
            }
        }
        _state.value = call.last.copy(phase = GroupCallPhase.ENDED)
    }

    /** Gives up the lost room and shows the call as reconnecting. */
    private suspend fun leaveRoom(call: Attendance) {
        val waiting = call.last.copy(
            phase = GroupCallPhase.RECONNECTING,
            screenSharing = screen?.running == true,
            dropped = false,
            error = null,
        )
        call.last = waiting
        _state.update { if (it?.isActive == true) waiting else it }
        _active.value?.leave()
        _active.value = null
        call.grant?.let { release(it) }
        call.grant = null
    }

    /** Stays in the room until the call in it ends; true when the room was lost and should be joined again. */
    private suspend fun attend(
        call: Attendance,
        room: CallRoom,
        joining: GroupCallState,
        displayName: String,
        video: Boolean,
    ): Boolean {
        call.reached = false
        try {
            val admitted = tokens.grant(room, video)
            call.grant = admitted
            val live = session(room, admitted, displayName)
            _active.value = live
            val camera = if (call.rejoining) call.last.cameraOn else video
            val muted = if (call.rejoining) call.last.micMuted else joining.micMuted
            live.connect(camera, micEnabled = !muted)
            screen?.let(live::resumeScreenShare)
            live.state.onEach { follow(call, it, room, joining.title, video) }.first { !it.isActive }
            return call.isLost(live.state.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.e(TAG, e) { "group call admission failed" }
            if (e is GroupCallRefused || !isStillMember(room)) {
                call.last = call.last.copy(error = "Couldn't join the call")
                return false
            }
            if (!call.rejoining) call.last = call.last.copy(error = "Couldn't join the call")
            return call.rejoining
        }
    }

    private suspend fun isStillMember(room: CallRoom): Boolean = room !is CallRoom.Group || directory.find(room.groupId) != null

    private suspend fun follow(
        call: Attendance,
        now: GroupCallState,
        room: CallRoom,
        title: String,
        video: Boolean,
    ) {
        call.reached = call.reached || now.phase == GroupCallPhase.CONNECTED
        if (call.isLost(now)) return
        val connectedAt = call.last.connectedAtMillis ?: clock.nowMillis().takeIf { now.phase == GroupCallPhase.CONNECTED }
        call.rejoining = call.rejoining && now.phase != GroupCallPhase.CONNECTED
        val next = now.copy(
            phase = if (call.rejoining && now.isActive) GroupCallPhase.RECONNECTING else now.phase,
            title = title,
            room = room,
            connectedAtMillis = connectedAt,
            // Between two rooms as well: Android ends a capture whose service loses the type.
            screenSharing = screen?.running == true,
            participants = now.participants.map { named(it) }.toImmutableList(),
        )
        if (next.isActive && next.notification() != call.last.notification()) showNotification(next)
        call.last = next
        // The SFU knows who is in the room. The broker's seat count does not: it keeps the seat of a device that
        // crashed or lost its network while leaving for hours, and nobody would be rung for that long.
        if (call.startedHere == null && next.phase == GroupCallPhase.CONNECTED) {
            val first = next.participants.all { it.isLocal }
            call.startedHere = first
            if (first && room is CallRoom.Group) call.ringing = scope.launch { ringMembers(room.groupId, video) }
        }
        call.met = call.met || next.participants.any { !it.isLocal }
        // leave() may already have ended it.
        _state.update { if (it?.isActive == true) next else it }
    }

    /** One history entry for the whole call; what rang for it is not logged once it was answered. */
    private fun log(call: GroupCallState, startedAt: Long, startedHere: Boolean, met: Boolean) {
        val ended = EndedCall(
            callId = UUID.randomUUID().toString(),
            peer = CallPeer(ByteArray(0), call.title),
            direction = if (startedHere) CallDirectionKind.OUTGOING else CallDirectionKind.INCOMING,
            video = call.cameraOn,
            reason = when {
                call.connectedAtMillis == null -> CallEndReason.FAILED
                met -> CallEndReason.HANGUP_LOCAL
                else -> CallEndReason.NO_ANSWER
            },
            startedAtMillis = startedAt,
            connectedAtMillis = call.connectedAtMillis.takeIf { met },
            endedAtMillis = clock.nowMillis(),
            quality = CallQualitySummary(null, null, null, null, null, bytesSent = 0, bytesReceived = 0, relayed = false),
            group = true,
        )
        listeners.forEach { it.onCallEnded(ended) }
    }

    private suspend fun ringMembers(groupId: ByteArray, video: Boolean) {
        val others = directory.find(groupId)?.members.orEmpty().filterNot { it.contentEquals(identity.userId) }
        // A big group is not woken for every call; its members see the call when they open it.
        if (others.size >= MAX_RUNG) return
        others.forEach { member ->
            rung += ringer.ring(listOf(member), video) { setGroupId(ByteString.copyFrom(groupId)) }
        }
    }

    private val names = ConcurrentHashMap<String, String>()

    /** The gateway knows no names, so other people's come from this device's contacts. */
    private suspend fun named(participant: GroupParticipant): GroupParticipant {
        if (participant.isLocal || participant.displayName.isNotEmpty()) return participant
        val userId = runCatching { participant.id.substringBefore(':').hexToBytes() }.getOrNull()?.takeIf { it.size == Ulid.BYTES }
            ?: return participant
        return participant.copy(displayName = names.getOrPut(participant.id) { peers.displayName(userId) })
    }

    private suspend fun session(room: CallRoom, grant: GroupCallGrant, displayName: String) = LiveKitGroupCall(
        context = context,
        roomId = room.id,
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
        linkKey = (room as? CallRoom.Link)?.link?.keyBytes(),
        admits = { room !is CallRoom.Group || directory.find(room.groupId)?.admits(it) == true },
        own = privacy.ownRoom(grant.callId),
    )

    private suspend fun release(grant: GroupCallGrant) {
        try {
            withTimeoutOrNull(RELEASE_TIMEOUT_MS) { tokens.release(grant) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The seat stays taken until it expires; joining again reuses it.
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
        callId = roomId,
        peerName = title,
        kind = CallNotificationKind.ONGOING,
        video = cameraOn,
        connectedAtMillis = connectedAtMillis,
        muted = micMuted,
        screenSharing = screenSharing || sharePending,
    )

    override fun decline(callId: String) = hangUp(callId)

    override fun hangUp(callId: String) {
        if (current(callId) != null) leave()
    }

    /** Until the service has the type a screen capture needs, no room can say that the screen is shared. */
    @Volatile private var sharePending = false

    /** Our screen while it is shared, through every room this call has to join. */
    @Volatile private var screen: SharedScreen? = null

    /** Phase 155: promotes the call service to mediaProjection, then starts presenting. */
    fun startScreenShare(request: ScreenShareRequest): Job = scope.launch {
        val live = _active.value ?: return@launch
        val call = _state.value?.takeIf { it.isActive } ?: return@launch
        if (sharePending || screen != null) return@launch
        sharePending = true
        val shared = SharedScreen(context, request) { stopScreenShare() }
        try {
            showNotification(call)
            if (!foreground.awaitMediaProjectionType()) {
                SafeLogger.w(TAG) { "mediaProjection foreground service unavailable; not sharing" }
            }
            screen = shared
            // Without the type Android refuses the capture itself, which the room then reports to the user.
            live.startScreenShare(shared).join()
        } finally {
            sharePending = false
            // Refused, or the call ended meanwhile. A room lost at this very moment leaves the capture for the next one.
            val refused = live.state.value.screenShareProblem != null || !shared.running
            if (refused || _state.value?.isActive != true) closeScreen()
            // In step again: with the type for as long as the screen is shared, without it when it could not be.
            showSharing()
        }
    }

    fun stopScreenShare() {
        closeScreen()
        _active.value?.stopScreenShare()
        showSharing()
    }

    private fun closeScreen() {
        val shared = screen ?: return
        screen = null
        // Waits for the capture thread, which may be the one that calls.
        scope.launch { shared.close() }
    }

    private fun showSharing() {
        val sharing = screen != null
        _state.update { if (it?.isActive == true) it.copy(screenSharing = sharing) else it }
        _state.value?.takeIf { it.isActive }?.let(::showNotification)
    }

    override fun stopScreenShare(callId: String) {
        if (current(callId) != null) stopScreenShare()
    }

    override fun toggleMute(callId: String) {
        current(callId)?.let { _active.value?.setMicEnabled(it.micMuted) }
    }

    private fun current(callId: String): GroupCallState? = _state.value?.takeIf { it.isActive && it.roomId == callId }

    private companion object {
        const val TAG = "GroupCallManager"
        const val MAX_RUNG = 32
        const val RELEASE_TIMEOUT_MS = 5_000L
        val REJOIN_PAUSES_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
    }
}
