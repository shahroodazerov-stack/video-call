package com.aether.core.network.http

import java.net.InetAddress
import java.util.Base64
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CertificatePinner
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class HttpStackTest {
    private val serverCert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val server = MockWebServer()
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val realPin = CertificatePinner.pin(serverCert.certificate)
    private val backupPin = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val otherPin = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 9 })

    @BeforeEach
    fun setUp() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory())
        // Bind to IPv4 loopback only and make the client resolve "localhost" to it; otherwise OkHttp retries a
        // failed TLS handshake on the ::1 route and the test observes a ConnectException instead of the pin error.
        server.start(loopback, 0)
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun client(pins: List<PinSet>, now: Long = 0): OkHttpAetherClient {
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(serverCert.certificate).build()
        val ok = OkHttpClientFactory.create(CertificatePinningPolicy(pins, { now })) {
            sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            dns { listOf(loopback) }
        }
        return OkHttpAetherClient(ok)
    }

    @Test
    fun `pin sets need a backup pin and valid sha256 digests`() {
        assertThrows<IllegalArgumentException> { PinSet("localhost", listOf(realPin), Long.MAX_VALUE) }
        assertThrows<IllegalArgumentException> { PinSet("localhost", listOf(realPin, realPin), Long.MAX_VALUE) }
        assertThrows<IllegalArgumentException> { PinSet("localhost", listOf(realPin, "sha1/AAAA"), Long.MAX_VALUE) }
        assertEquals(2, PinSet("localhost", listOf(realPin, backupPin), Long.MAX_VALUE).digests().size)
    }

    @Test
    fun `matching primary or backup pin connects and returns the body`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).addHeader("X-Test", "1").body("hello").build())
        val response = client(listOf(PinSet("localhost", listOf(backupPin, realPin), Long.MAX_VALUE)))
            .execute(HttpRequest.get(server.url("/healthz").toString()))
        assertEquals(200, response.code)
        assertEquals("1", response.header("x-test"))
        assertArrayEquals("hello".toByteArray(), response.body)
        assertTrue(response.isSuccessful)
        assertEquals(HttpEngineKind.OKHTTP, response.engine)
    }

    @Test
    fun `a POST with nothing to say is sent with an empty body`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("ok").build())
        val response = client(emptyList())
            .execute(HttpRequest("POST", server.url("/join").toString(), body = null))
        assertEquals(200, response.code)
        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("0", sent.headers["Content-Length"])
    }

    @Test
    fun `mismatched pins are rejected but expired pin sets fall back to WebPKI`() {
        server.enqueue(MockResponse.Builder().body("x").build())
        val pins = listOf(PinSet("localhost", listOf(backupPin, otherPin), expiresAtMillis = 1_000))
        assertThrows<SSLPeerUnverifiedException> {
            runBlocking { client(pins, now = 0).execute(HttpRequest.get(server.url("/").toString())) }
        }
        server.enqueue(MockResponse.Builder().body("x").build())
        val after = runBlocking { client(pins, now = 2_000).execute(HttpRequest.get(server.url("/").toString())) }
        assertEquals(200, after.code)
    }

    @Test
    fun `oversized responses fail and request bodies are sent`() = runTest {
        server.enqueue(MockResponse.Builder().body("x".repeat(100)).build())
        val c = client(emptyList())
        assertThrows<ResponseTooLargeException> {
            runBlocking { c.execute(HttpRequest.get(server.url("/").toString()).let { HttpRequest("GET", it.url, maxResponseBytes = 10) }) }
        }
        server.enqueue(MockResponse.Builder().code(201).build())
        val post = HttpRequest("POST", server.url("/v1/x").toString(), body = byteArrayOf(1, 2, 3), contentType = "application/x-protobuf")
        val response = c.execute(post)
        assertEquals(201, response.code)
        server.takeRequest()
        val recorded = server.takeRequest()
        assertEquals("application/x-protobuf", recorded.headers["Content-Type"])
        assertArrayEquals(byteArrayOf(1, 2, 3), recorded.body?.toByteArray())
    }

    @Test
    fun `network config derives host and urls`() {
        val config = NetworkConfig("https://relay.aether.example:8443/")
        assertEquals("relay.aether.example", config.apiHost)
        assertEquals("https://relay.aether.example:8443/v1/relay/ws", config.url("/v1/relay/ws"))
        assertThrows<IllegalArgumentException> { NetworkConfig("http://plain") }
    }
}
