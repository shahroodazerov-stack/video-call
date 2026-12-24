package com.aether.core.webrtc.group

import com.aether.core.common.toHex
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.StateFlow

/**
 * Admission to a group call room, minted by the backend's LiveKit token endpoint (bound in `:app`). The token's
 * participant identity must be this device's call participant id (`<userIdHex>:<deviceId>`), which is also the key
 * id of its media sender key.
 */
class GroupCallGrant(
    val url: String,
    val token: String,
    /** Opaque id shared by all members; scopes the E2EE key envelopes (1–64 bytes). */
    val callId: ByteArray,
    /** Nobody was in the room before this device: it starts the call. */
    val first: Boolean = false,
) {
    override fun toString(): String = "GroupCallGrant(url=$url, token=[REDACTED])"
}

/** Bound in `:app`: asks the backend to admit this device to the group's call (creating the room if needed). */
fun interface GroupCallTokenProvider {
    suspend fun grant(groupId: ByteArray, video: Boolean): GroupCallGrant

    /** This device left the call: gives its place in the room back. */
    suspend fun release(groupId: ByteArray) = Unit
}

/** A group as this device knows it. [members] are the account ids of its active members, this account included. */
class GroupCallInfo(val title: String, val selfName: String, val members: List<ByteArray>) {
    fun hasMember(userId: ByteArray): Boolean = members.any { it.contentEquals(userId) }

    /** The gateway admits whoever knows the room, so it is each device that decides who belongs there. */
    fun admits(participantId: String): Boolean = members.any { it.toHex() == participantId.substringBefore(':') }
}

/** Bound in `:app`: looks a group up in the local database, `null` when this account is not in it. */
fun interface GroupCallDirectory {
    suspend fun find(groupId: ByteArray): GroupCallInfo?
}

/** The group calls of this device, as the 1:1 calls see them: both use the same microphone. */
interface GroupCalls {
    val state: StateFlow<GroupCallState?>
    fun join(groupId: ByteArray, title: String, displayName: String, video: Boolean)
    fun leave()
}

enum class GroupCallPhase { CONNECTING, CONNECTED, RECONNECTING, ENDED }

data class GroupParticipant(
    /** Call participant id (`<userIdHex>:<deviceId>`), the LiveKit identity. */
    val id: String,
    val displayName: String,
    val isLocal: Boolean,
    val audioLevel: Float = 0f,
    val speaking: Boolean = false,
    val micOn: Boolean = true,
    val cameraOn: Boolean = false,
    val screenSharing: Boolean = false,
    val handRaised: Boolean = false,
    /** Server join order; keeps tiles stable when nobody is speaking. */
    val joinOrder: Int = 0,
)

data class GroupCallState(
    val groupIdHex: String,
    val phase: GroupCallPhase,
    val participants: ImmutableList<GroupParticipant> = persistentListOf(),
    /** Ids ordered by LiveKit's active-speaker ranking (loudest first). */
    val activeSpeakers: ImmutableList<String> = persistentListOf(),
    val micMuted: Boolean = false,
    val cameraOn: Boolean = false,
    val screenSharing: Boolean = false,
    /** Binaural placement of speakers (Phase 156; headphones only). */
    val spatialAudio: Boolean = false,
    val error: String? = null,
    val title: String = "",
    val connectedAtMillis: Long? = null,
) {
    val isActive: Boolean get() = phase != GroupCallPhase.ENDED

    companion object {
        const val MAX_PARTICIPANTS = 64
    }
}
