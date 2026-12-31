package com.aether.core.network.server

import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.OkHttpClientFactory
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ServerCodeTest {
    private val pin = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })

    @Test
    fun `parses a code and writes it back`() {
        val text = "aether-server:v1/$pin/192.168.1.23:8443,[fd00::5]:8443,home.example.org:8443"
        val code = ServerCode.parse(" \u200F$text\n")!!
        assertEquals(listOf("192.168.1.23", "fd00::5", "home.example.org"), code.hosts)
        assertEquals(8443, code.port)
        assertEquals(text, code.encoded)
    }

    @Test
    fun `carries the key of a private gateway without printing it`() {
        val text = "aether-server:v1/$pin.abcdefghijklmnopqrstuv/192.168.1.23:443"
        val code = ServerCode.parse(text)!!
        assertEquals("abcdefghijklmnopqrstuv", code.key)
        assertEquals(text, code.encoded)
        assertFalse(code.toString().contains("abcdefgh"))
    }

    @Test
    fun `never asks a resolver for the Tor address`() {
        val onion = "a".repeat(56) + ".onion"
        val code = ServerCode.parse("aether-server:v1/$pin/192.168.1.23:443,$onion:443")!!
        assertEquals(onion, code.onionHost)
        assertEquals(listOf("192.168.1.23"), code.directHosts)
        val asked = mutableListOf<String>()
        val fallback = okhttp3.Dns { name ->
            asked += name
            emptyList()
        }
        // With a Tor address the lookup is a stand-in: the socket goes into Tor whatever it is given.
        listOf(code, ServerCode.parse("aether-server:v1/$pin/$onion:443")!!).forEach { gateway ->
            val found = PinnedServerTls(gateway).dns(fallback).lookup(PinnedServerTls.HOST)
            assertEquals(listOf("127.0.0.1"), found.map { it.hostAddress })
        }
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `rejects anything else`() {
        listOf(
            "",
            "https://192.168.1.23:8443",
            "aether-server:v1/short/192.168.1.23:8443",
            "aether-server:v1/$pin/",
            "aether-server:v1/$pin/192.168.1.23",
            "aether-server:v1/$pin/192.168.1.23:0",
            "aether-server:v1/$pin/a:1,b:2",
            "aether-server:v1/$pin/user@evil:8443",
        ).forEach { assertNull(ServerCode.parse(it), it) }
    }

    @Test
    fun `connects to the pinned key whatever the certificate names, and to no other`() {
        val held = HeldCertificate.Builder().commonName("aether-dev").addSubjectAlternativeName("localhost").build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(held).build().sslSocketFactory())
        server.enqueue(MockResponse(body = "ok"))
        server.start()
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(held.certificate.publicKey.encoded)
            val right = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            fun client(tls: PinnedServerTls): OkHttpClient =
                OkHttpClientFactory.create(CertificatePinningPolicy(emptyList()) { 0L }) {
                    tls.applyTo(this)
                    dns(tls.dns(Dns.SYSTEM))
                    proxy(Proxy.NO_PROXY)
                    callTimeout(10, TimeUnit.SECONDS)
                }

            val trusted = PinnedServerTls(ServerCode(right, listOf("127.0.0.1"), server.port))
            client(trusted).newCall(Request.Builder().url(trusted.baseUrl + "/x").build()).execute()
                .use { assertEquals("ok", it.body.string()) }
            // No server name in the hello: the placeholder host would identify the app on the wire.
            assertEquals(emptyList<String>(), server.takeRequest().handshakeServerNames)

            val wrong = PinnedServerTls(ServerCode(pin, listOf("127.0.0.1"), server.port))
            assertThrows(IOException::class.java) {
                client(wrong).newCall(Request.Builder().url(wrong.baseUrl + "/x").build()).execute().close()
            }
        } finally {
            server.close()
        }
    }
}
