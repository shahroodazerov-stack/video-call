package com.aether.core.sync.calls

import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.ApiException
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.http.TrafficCategory
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GroupCallRoomsTest {
    private val group = byteArrayOf(1, 2, 3, 4)
    private val room = GroupCallRooms.roomFor(group)

    private class FakeHttp(var reply: (HttpRequest) -> HttpResponse) : AetherHttpClient {
        val requests = mutableListOf<HttpRequest>()
        override val engine = HttpEngineKind.OKHTTP

        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return reply(request)
        }
    }

    private fun response(code: Int, body: String = "") = HttpResponse(code, emptyMap(), body.toByteArray(), "h2", HttpEngineKind.OKHTTP)

    private fun rooms(http: FakeHttp): GroupCallRooms {
        val config = NetworkConfig(apiBaseUrl = "https://api.aether.test")
        return GroupCallRooms(AuthenticatedHttp({ http }, config) { "tok" })
    }

    @Test
    fun `room ids are deterministic per group`() {
        assertEquals(room, GroupCallRooms.roomFor(byteArrayOf(1, 2, 3, 4)))
        assertNotEquals(room, GroupCallRooms.roomFor(byteArrayOf(1, 2, 3, 5)))
        assertThrows<IllegalArgumentException> { GroupCallRooms.roomFor(ByteArray(0)) }
    }

    @Test
    fun `join posts the derived room and returns the grant`() = runTest {
        val http = FakeHttp {
            response(
                200,
                """{"room":"$room","url":"wss://sfu.test","token":"jwt","expires_at":1700,"participants":2,"max_participants":50}""",
            )
        }
        val grant = rooms(http).join(group)
        assertEquals(room, grant.room)
        assertEquals("wss://sfu.test", grant.url)
        assertEquals("jwt", grant.token)
        assertEquals(1700L, grant.expiresAtEpochSeconds)
        assertEquals(2, grant.participants)
        assertEquals(50, grant.maxParticipants)
        assertFalse(grant.toString().contains("jwt"))

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://api.aether.test/v1/calls/rooms", request.url)
        assertEquals("""{"room":"$room"}""", request.body!!.decodeToString())
        assertEquals(TrafficCategory.VOICE_CALLS, request.category)
    }

    @Test
    fun `join rejects malformed grants and foreign rooms`() = runTest {
        val other = GroupCallRooms.roomFor(byteArrayOf(9))
        val http = FakeHttp { response(200, "nope") }
        assertEquals("malformed room grant", assertThrows<IOException> { rooms(http).join(group) }.message)
        http.reply = { response(200, """{"room":"bad","url":"u","token":"t"}""") }
        assertEquals("malformed room id", assertThrows<IOException> { rooms(http).join(group) }.message)
        http.reply = { response(200, """{"room":"$other","url":"u","token":"t"}""") }
        assertEquals("broker admitted to an unexpected room", assertThrows<IOException> { rooms(http).join(group) }.message)
        http.reply = { response(403, """{"code":"room_full"}""") }
        assertEquals("room_full", assertThrows<ApiException> { rooms(http).join(group) }.errorCode)
    }

    @Test
    fun `leave tolerates missing rooms and an unavailable broker`() = runTest {
        val http = FakeHttp { response(204) }
        rooms(http).leave(room)
        assertEquals("DELETE", http.requests.single().method)
        assertTrue(http.requests.single().url.endsWith("/v1/calls/rooms/$room/participant"))

        http.reply = { response(404) }
        rooms(http).leave(room)
        http.reply = { response(503) }
        rooms(http).leave(room)
        http.reply = { response(500) }
        assertEquals(500, assertThrows<ApiException> { rooms(http).leave(room) }.status)
    }

    @Test
    fun `call links are made, looked up, joined and deleted without telling the key`() = runTest {
        val token = "AbCdEfGhIjKlMnOpQrStUv"
        val http = FakeHttp { response(201, """{"token":"$token","video":true,"creator":"$room","created_at":1,"participants":0}""") }
        val config = NetworkConfig(apiBaseUrl = "https://api.aether.test")
        val links = CallLinks(AuthenticatedHttp({ http }, config) { "tok" }, rooms(http), "aether.test")
        val link = links.create(video = true)
        assertEquals("https://aether.test/call/$token#${link.key}", links.url(link))
        assertEquals("""{"video":true}""", http.requests.last().body!!.decodeToString())
        assertEquals(room.toString(), links.find(token)?.creator)
        http.reply = { response(200, """{"room":"$room","url":"wss://sfu.test","token":"jwt","participants":1}""") }
        assertEquals(room, links.join(token).room)
        http.reply = { response(204) }
        links.delete(token)
        val paths = listOf("", "/$token", "/$token/join", "/$token")
        assertEquals(paths.map { "https://api.aether.test/v1/calls/links$it" }, http.requests.map { it.url })
        assertTrue(http.requests.none { link.key in it.url || link.key in it.body?.decodeToString().orEmpty() })
        http.reply = { response(404, """{"code":"not_found"}""") }
        assertEquals(null, links.find(token))
        links.delete(token)
    }
}
