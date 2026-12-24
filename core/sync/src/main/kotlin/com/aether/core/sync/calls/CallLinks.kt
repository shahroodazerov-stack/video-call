package com.aether.core.sync.calls

import com.aether.core.common.navigation.AetherLinks
import com.aether.core.common.navigation.CallLink
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** What the gateway knows about a call link. It never learns the key. */
@Serializable
class CallLinkInfo(
    val token: String,
    val video: Boolean = false,
    /** Account id (ULID) of whoever made the link. */
    val creator: String = "",
    val participants: Int = 0,
)

/** Client of the gateway's call links (`/v1/calls/links*`); [host] is the App Links host the shared URLs live on. */
class CallLinks(private val http: AuthenticatedHttp, private val rooms: GroupCallRooms, private val host: String) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Makes a link. The key is drawn here and is only in the returned link, so it cannot be looked up again. */
    suspend fun create(video: Boolean): CallLink {
        val body = json.encodeToString(CreateBody.serializer(), CreateBody(video)).toByteArray()
        val made = info(request("POST", LINKS, body))
        return CallLink.of(made.token, CallLink.newKey()) ?: throw IOException("malformed call link token")
    }

    /** `null` when the link does not exist (any more). */
    suspend fun find(token: String): CallLinkInfo? = http.executeOrNull(get("$LINKS/$token"))?.let { info(it.body) }

    suspend fun join(token: String): GroupCallRoomGrant = rooms.parseGrant(request("POST", "$LINKS/$token/join", null))

    /** Nobody can join with the link any more; those in the call stay. */
    suspend fun delete(token: String) {
        http.executeOrNull(HttpRequest("DELETE", http.url("$LINKS/$token"), category = TrafficCategory.VOICE_CALLS))
    }

    fun url(link: CallLink): String = AetherLinks.call(host, link)

    private fun get(path: String) = HttpRequest("GET", http.url(path), category = TrafficCategory.VOICE_CALLS)

    private suspend fun request(method: String, path: String, body: ByteArray?): ByteArray = http.execute(
        HttpRequest(
            method,
            http.url(path),
            body = body,
            contentType = AuthenticatedHttp.JSON,
            category = TrafficCategory.VOICE_CALLS,
        ),
    ).body

    private fun info(body: ByteArray): CallLinkInfo = try {
        json.decodeFromString(CallLinkInfo.serializer(), body.decodeToString())
    } catch (e: SerializationException) {
        throw IOException("malformed call link", e)
    }

    @Serializable
    private class CreateBody(val video: Boolean)

    private companion object {
        const val LINKS = "v1/calls/links"
    }
}
