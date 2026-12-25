package com.aether.core.sync.calls

import com.aether.core.common.id.Ulid
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A LiveKit admission minted by the gateway's room broker (`backend/internal/calls/rooms.go`). */
class GroupCallRoomGrant(
    val room: Ulid,
    val url: String,
    val token: String,
    val expiresAtEpochSeconds: Long,
    val participants: Int,
    val maxParticipants: Int,
) {
    override fun toString(): String = "GroupCallRoomGrant(room=$room, participants=$participants, token=[REDACTED])"
}

/**
 * Client of the group-call room broker (`/v1/calls/rooms*`, authenticated). Every member of a group derives the same
 * room id from the group id ([roomFor]) and asks the broker to create-or-join it, so concurrent "start call" taps
 * converge on one room without a coordination round trip. Media stays end-to-end encrypted (SFrame keys travel over
 * the Signal sessions), so the room id only needs to be unguessable to non-members of the group.
 */
class GroupCallRooms(private val http: AuthenticatedHttp) {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Creates the group's room if absent and joins it (`POST /v1/calls/rooms {"room": …}`). */
    suspend fun join(groupId: ByteArray): GroupCallRoomGrant {
        val room = roomFor(groupId)
        val body = json.encodeToString(CreateBody.serializer(), CreateBody(room.toString())).toByteArray()
        val response = http.execute(
            HttpRequest("POST", http.url(ROOMS), body = body, contentType = AuthenticatedHttp.JSON, category = TrafficCategory.VOICE_CALLS),
        )
        return parseGrant(response.body, room)
    }

    /** The grant in a broker's reply; [expected] is the room that was asked for, when the caller knows it. */
    internal fun parseGrant(body: ByteArray, expected: Ulid? = null): GroupCallRoomGrant {
        val grant = try {
            json.decodeFromString(GrantJson.serializer(), body.decodeToString())
        } catch (e: SerializationException) {
            throw IOException("malformed room grant", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("malformed room grant", e)
        }
        val granted = Ulid.parseOrNull(grant.room) ?: throw IOException("malformed room id")
        if (expected != null && granted != expected) throw IOException("broker admitted to an unexpected room")
        return GroupCallRoomGrant(granted, grant.url, grant.token, grant.expiresAt, grant.participants, grant.maxParticipants)
    }

    /** Releases this device's slot (`DELETE /v1/calls/rooms/{room}/participant`); a missing room is not an error. */
    suspend fun leave(room: Ulid) {
        try {
            val url = http.url("$ROOMS/$room/participant")
            http.executeOrNull(HttpRequest("DELETE", url, category = TrafficCategory.VOICE_CALLS))
        } catch (e: ApiException) {
            if (e.status != SERVICE_UNAVAILABLE) throw e
        }
    }

    @Serializable
    private class CreateBody(val room: String)

    @Serializable
    private class GrantJson(
        val room: String,
        val url: String,
        val token: String,
        @SerialName("expires_at") val expiresAt: Long = 0,
        val participants: Int = 0,
        @SerialName("max_participants") val maxParticipants: Int = 0,
    )

    companion object {
        private const val ROOMS = "v1/calls/rooms"
        private const val SERVICE_UNAVAILABLE = 503
        private const val ULID_BYTES = 16
        private val DOMAIN = "Aether_GroupCallRoom_v1".toByteArray()

        /** Deterministic 128-bit room id: the first 16 bytes of SHA-256(domain ‖ group id), as a ULID. */
        fun roomFor(groupId: ByteArray): Ulid {
            require(groupId.isNotEmpty()) { "group id required" }
            val digest = MessageDigest.getInstance("SHA-256").apply {
                update(DOMAIN)
                update(groupId)
            }.digest()
            return Ulid.fromBytes(digest.copyOf(ULID_BYTES))
        }
    }
}
