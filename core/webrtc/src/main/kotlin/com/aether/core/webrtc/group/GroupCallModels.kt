package com.aether.core.webrtc.group

import com.aether.core.common.navigation.CallLink
import com.aether.core.common.toHex
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.session.ScreenShareProblem
import java.io.IOException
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
) {
    override fun toString(): String = "GroupCallGrant(url=$url, token=[REDACTED])"
}

/** Where a call with more than two people takes place. */
sealed interface CallRoom {
    /** Names the call on this device: in notifications, navigation and [GroupCallState]. */
    val id: String

    /** The call of a group, open to its members. */
    class Group(val groupId: ByteArray) : CallRoom {
        override val id: String = groupId.toHex()
    }

    /** The room of a call link, open to whoever holds it. */
    class Link(val link: CallLink) : CallRoom {
        override val id: String get() = link.token
    }
}

/** Bound in `:app`: asks the backend to admit this device to a call (creating a group's room if needed). */
/** The broker will not let this device in, now or later: trying again is no use. */
class GroupCallRefused(cause: Throwable) : IOException("not admitted to the room", cause)

fun interface GroupCallTokenProvider {
    /** Throws [GroupCallRefused] when it is no use to ask again. */
    suspend fun grant(room: CallRoom, video: Boolean): GroupCallGrant

    /** This device left the call: gives its place in the room back. */
    suspend fun release(grant: GroupCallGrant) = Unit

    /** Makes a room that anyone can be asked into. */
    suspend fun newLink(video: Boolean): CallLink = throw UnsupportedOperationException("no call links")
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

    /** Joins the call in [room]. While a call is active this returns to it instead. */
    fun join(room: CallRoom, title: String, displayName: String, video: Boolean, micOn: Boolean = true)

    /** Makes a room that anyone can be asked into. */
    suspend fun newRoom(video: Boolean): CallRoom.Link

    /** Rings [userId] into the active call; only a [CallRoom.Link] takes in people from outside a group. */
    fun invite(userId: ByteArray)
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
    /** Whether the track of the camera or the screen is here to be shown; it arrives after [cameraOn] or [screenSharing]. */
    val cameraReady: Boolean = false,
    val screenReady: Boolean = false,
    val handRaised: Boolean = false,
    /** Server join order; keeps tiles stable when nobody is speaking. */
    val joinOrder: Int = 0,
)

data class GroupCallState(
    val roomId: String,
    val phase: GroupCallPhase,
    val participants: ImmutableList<GroupParticipant> = persistentListOf(),
    /** Ids ordered by LiveKit's active-speaker ranking (loudest first). */
    val activeSpeakers: ImmutableList<String> = persistentListOf(),
    val micMuted: Boolean = false,
    val cameraOn: Boolean = false,
    val screenSharing: Boolean = false,
    /** Why our screen is not shared although the user asked for it; gone after a few seconds. */
    val screenShareProblem: ScreenShareProblem? = null,
    /** Binaural placement of speakers (Phase 156; headphones only). */
    val spatialAudio: Boolean = false,
    /** Where the room's sound plays; `null` until the audio devices are known. */
    val audioRoute: AudioRoute? = null,
    val audioRoutes: ImmutableList<AudioRoute> = persistentListOf(),
    val frontCamera: Boolean = true,
    val error: String? = null,
    val title: String = "",
    val room: CallRoom? = null,
    val connectedAtMillis: Long? = null,
    /** The room was lost without anyone leaving it, so the call should be joined again. */
    val dropped: Boolean = false,
) {
    val isActive: Boolean get() = phase != GroupCallPhase.ENDED

    companion object {
        const val MAX_PARTICIPANTS = 64
    }
}
