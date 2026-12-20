package com.aether.core.network.relay

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.network.http.AetherHttpStack
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.CronetEngineSource
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.http.OkHttpClientFactory
import java.util.Base64
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DeviceTokenAuthenticatorTest {
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val server = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        start()
    }
    private val clock = FakeClock()
    private val user = Ulid.parse("01HZY3M8K4V6Q2W9R5T7X1C0BA")
    private val signed = mutableListOf<ByteArray>()

    @AfterEach
    fun tearDown() = server.close()

    private class MemoryCache : AuthTokenCache {
        var entry: CachedAuthToken? = null

        override suspend fun loadToken() = entry

        override suspend fun storeToken(token: CachedAuthToken) {
            entry = token
        }

        override suspend fun clearToken() {
            entry = null
        }
    }

    private fun authenticator(cache: AuthTokenCache? = null): DeviceTokenAuthenticator {
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val ok = OkHttpClientFactory.create(CertificatePinningPolicy(emptyList()) { 0 }) {
            sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
        }
        val stack = AetherHttpStack(CronetEngineSource { null }, ok, { it.run() })
        val credentials = object : DeviceCredentials {
            override suspend fun userId() = user
            override suspend fun deviceId() = 2
            override suspend fun sign(message: ByteArray): ByteArray {
                signed += message
                return ByteArray(64) { 5 }
            }
        }
        return DeviceTokenAuthenticator(stack, NetworkConfig(server.url("/").toString()), credentials, clock, cache)
    }

    private fun enqueueFlow(token: String) {
        val nonce = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        server.enqueue(MockResponse.Builder().body("""{"nonce":"$nonce","expires_in":120}""").build())
        server.enqueue(MockResponse.Builder().body("""{"access_token":"$token","token_type":"Bearer","expires_in":3600}""").build())
    }

    @Test
    fun `signs the gateway's device auth message and caches the token until near expiry`() = runTest {
        val auth = authenticator()
        enqueueFlow("jwt-1")
        assertEquals("jwt-1", auth.token(forceRefresh = false))
        assertEquals("jwt-1", auth.token(forceRefresh = false))
        assertEquals(2, server.requestCount)

        val challenge = server.takeRequest()
        assertEquals("/v1/auth/challenge", challenge.url.encodedPath)
        assertTrue(challenge.body!!.utf8().contains("\"user_id\":\"$user\""))
        val tokenRequest = server.takeRequest().body!!.utf8()
        assertTrue(tokenRequest.contains("\"device_id\":2") && tokenRequest.contains("\"signature\":\"BQUF"))
        assertArrayEquals("AETHER-AUTH-V1".toByteArray() + ByteArray(32) { 1 } + user.toBytes() + byteArrayOf(2), signed.single())

        clock.advanceBy(3_600_000 - 60_000)
        enqueueFlow("jwt-2")
        assertEquals("jwt-2", auth.token(forceRefresh = false))
        enqueueFlow("jwt-3")
        assertEquals("jwt-3", auth.token(forceRefresh = true))
    }

    @Test
    fun `a persisted token survives a restart but never crosses registrations`() = runTest {
        val cache = MemoryCache()
        enqueueFlow("jwt-1")
        assertEquals("jwt-1", authenticator(cache).token(forceRefresh = false))
        assertEquals(2, server.requestCount)

        // A new process (fresh authenticator) reuses the persisted token without a challenge round trip.
        assertEquals("jwt-1", authenticator(cache).token(forceRefresh = false))
        assertEquals(2, server.requestCount)

        // A cached token issued to another device of the account is ignored.
        cache.entry = CachedAuthToken(user, deviceId = 3, token = "foreign", expiresAtMillis = Long.MAX_VALUE)
        enqueueFlow("jwt-2")
        assertEquals("jwt-2", authenticator(cache).token(forceRefresh = false))
        assertEquals("jwt-2", cache.entry?.token)
        assertEquals(2, cache.entry?.deviceId)
    }

    @Test
    fun `a malformed gateway answer is an IOException the relay can retry, not a crash`() = runTest {
        val auth = authenticator()
        val bodies = listOf(
            "<html>captive portal</html>",
            """{"nonce":"***not base64***"}""",
            """{"nonce":"AQI="}""",
        )
        for (body in bodies) {
            server.enqueue(MockResponse.Builder().body(body).build())
            assertThrows<AuthenticationException> { auth.token(forceRefresh = false) }
        }
        val nonce = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        server.enqueue(MockResponse.Builder().body("""{"nonce":"$nonce"}""").build())
        server.enqueue(MockResponse.Builder().body("""{"access_token":"","expires_in":3600}""").build())
        assertThrows<AuthenticationException> { auth.token(forceRefresh = false) }
        assertTrue(signed.size == 1)

        enqueueFlow("jwt-ok")
        assertEquals("jwt-ok", auth.token(forceRefresh = false))
    }
}
