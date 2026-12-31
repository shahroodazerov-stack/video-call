package com.aether.core.network.server

import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MovedGatewayTest {
    @Test
    fun `a call to an address that no longer answers asks the gateway where it is now`() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(PinnedServerTls.HOST).build()
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        server.start(loopback, 0)
        try {
            val onion = "a".repeat(56) + ".onion"
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.certificate.publicKey.encoded)
            val pin = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            // Nothing listens on the old address.
            val old = ServerCode(pin, listOf("127.0.0.2", onion), server.port)
            val new = old.copy(hosts = listOf("127.0.0.1", onion))
            server.enqueue(MockResponse.Builder().body(new.encoded).build())
            server.enqueue(MockResponse.Builder().code(101).addHeader("Connection", "Upgrade").addHeader("Upgrade", "websocket").build())
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val client = OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .dns(Dns { listOf(loopback) })
                .proxy(Proxy.NO_PROXY)
                .build()
            val learned = LinkedBlockingQueue<ServerCode>()
            val tunnel = LocalRelayTunnel(old, client, learned::add)
            val port = tunnel.url.substringAfter("turn:127.0.0.1:").substringBefore('?').toInt()
            Socket(loopback, port).use {
                assertEquals(new, learned.poll(10, TimeUnit.SECONDS))
                assertEquals("/v1/gateway/code", server.takeRequest(10, TimeUnit.SECONDS)?.url?.encodedPath)
                assertEquals("/v1/relay/turn", server.takeRequest(10, TimeUnit.SECONDS)?.url?.encodedPath)
            }
        } finally {
            server.close()
        }
    }
}
