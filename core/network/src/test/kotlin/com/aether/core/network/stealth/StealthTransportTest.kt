package com.aether.core.network.stealth

import com.aether.core.common.time.Clock
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.transport.AetherTransportSocket
import com.aether.core.network.transport.FrameConnection
import com.aether.core.network.transport.FrameConnector
import com.aether.core.network.transport.JvmStealthSession
import com.aether.core.network.transport.StealthConnector
import com.aether.core.network.transport.StealthHttpClient
import com.aether.core.network.transport.TransportKind
import com.aether.core.network.transport.TransportUnavailableException
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StealthTransportTest {
    private class FakeClock(var now: Long = 1_750_000_000_000L) : Clock {
        override fun nowMillis(): Long = now
        override fun monotonicNanos(): Long = now * 1_000_000L
    }

    @Test
    fun bridgeDescriptorUriRoundTripAndValidation() {
        val (_, pub) = StealthCrypto.generateX25519KeyPair()
        val pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(pub)
        val desc = BridgeDescriptor(
            id = "ir-edge-01",
            mode = BridgeMode.REALITY,
            endpointHost = "198.51.100.42",
            port = 443,
            coverSni = "www.cloudflare.com",
            bridgePubkey = pubB64,
            shortId = "a1b2c3d4",
            weight = 120,
            expiresAtSeconds = 1_900_000_000L,
        )
        val uri = desc.toUri()
        assertTrue(uri.startsWith(BridgeDescriptor.URI_PREFIX))
        val parsed = BridgeDescriptor.parseUri(uri, nowSeconds = 1_750_000_000L)
        assertEquals(desc, parsed)
        assertTrue(parsed.isPinnedIp)
        assertEquals("198.51.100.42", parsed.pinnedInetAddressOrNull()?.hostAddress)
        assertArrayEquals(pub, parsed.pubkeyBytes())
        assertArrayEquals(byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte()), parsed.shortIdBytes())
    }

    @Test
    fun bridgeDescriptorRejectsExpiredAndVerifiesEd25519Signature() {
        val (_, pub) = StealthCrypto.generateX25519KeyPair()
        val pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(pub)
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val rawOpPub = kp.public.encoded.takeLast(32).toByteArray()

        val unsigned = BridgeDescriptor(
            id = "cdn-front-01",
            mode = BridgeMode.CDN_WS,
            endpointHost = "104.16.132.229",
            port = 443,
            coverSni = "cdn.example.net",
            hostHeader = "edge.example.net",
            coverPath = "/api/v2/events",
            bridgePubkey = pubB64,
            shortId = "01020304",
            expiresAtSeconds = 1_800_000_000L,
        )
        val sig = Signature.getInstance("Ed25519").run {
            initSign(kp.private)
            update(unsigned.signingBytes())
            sign()
        }
        val signed = unsigned.copy(signature = Base64.getUrlEncoder().withoutPadding().encodeToString(sig))
        val verifier: (ByteArray, ByteArray, ByteArray) -> Boolean = { _, msg, s ->
            Signature.getInstance("Ed25519").run {
                initVerify(kp.public)
                update(msg)
                verify(s)
            }
        }
        assertTrue(signed.verifySignature(rawOpPub, verifier))
        assertFalse(signed.copy(port = 8443).verifySignature(rawOpPub, verifier))

        val expiredResult = runCatching { BridgeDescriptor.parseUri(signed.toUri(), nowSeconds = 1_800_000_001L) }
        assertTrue(expiredResult.isFailure)
    }

    @Test
    fun pinnedDohHandlesLiteralsPinnedOverridesAndRfc1035Parsing() {
        val doh = PinnedDohResolver(bootstrapEndpoints = emptyList(), fallbackSystemDns = false)
        // Literal IPv4 resolves locally with zero network queries.
        assertEquals(listOf(InetAddress.getByName("198.51.100.7")), doh.lookup("198.51.100.7"))

        // Pinned host override resolves with zero network queries.
        doh.pinAddress("front.example.org", "203.0.113.9")
        assertEquals(listOf(InetAddress.getByName("203.0.113.9")), doh.lookup("front.example.org"))

        // Unknown host fails closed when no DoH endpoints are reachable.
        assertTrue(runCatching { doh.lookup("blocked-origin.invalid") }.isFailure)

        // Verify RFC 1035 wire query & response parsing.
        val query = PinnedDohResolver.buildDnsQuery("cdn.example.com", 1)
        assertTrue(query.size > 12)
        val response = buildSyntheticDnsResponse("cdn.example.com", byteArrayOf(104, 16, 1, 2), ttl = 300)
        val (ips, ttl) = PinnedDohResolver.parseDnsResponse(response)
        assertEquals(listOf(InetAddress.getByAddress(byteArrayOf(104, 16, 1, 2))), ips)
        assertEquals(300L, ttl)
    }

    @Test
    fun bridgePoolFailsOverOnCooldownAndSupportsIranBlackoutPreset() {
        val clock = FakeClock(1_750_000_000_000L)
        val (_, pub) = StealthCrypto.generateX25519KeyPair()
        val pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(pub)
        val primary = BridgeDescriptor(
            id = "b1",
            mode = BridgeMode.REALITY,
            endpointHost = "198.51.100.1",
            port = 443,
            coverSni = "a.example",
            bridgePubkey = pubB64,
            shortId = "11223344",
            weight = 200,
        )
        val backup = BridgeDescriptor(
            id = "b2",
            mode = BridgeMode.CDN_WS,
            endpointHost = "198.51.100.2",
            port = 443,
            coverSni = "b.example",
            bridgePubkey = pubB64,
            shortId = "55667788",
            weight = 100,
        )
        val pool = BridgePool(clock, listOf(backup, primary))

        assertEquals("b1", pool.selectNext()?.id)
        pool.recordFailure("b1")
        // b1 is now in cooldown -> immediately fails over to b2
        assertEquals("b2", pool.selectNext()?.id)
        pool.resetCooldowns()
        assertEquals("b1", pool.selectNext()?.id)

        pool.setIranBlackoutMode(true)
        assertTrue(pool.stealthEnabled)
        assertTrue(pool.forceRelayCalls)
        assertTrue(pool.state.value.foregroundKeepalive)
        assertTrue(pool.state.value.iranBlackoutMode)
    }

    @Test
    fun stealthCryptoMatchesRfc7748X25519AndAeadRoundTrip() {
        // RFC 7748 Section 6.1 test vector
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubExpected = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPubExpected = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val sharedExpected = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        assertArrayEquals(alicePubExpected, StealthCrypto.x25519PublicKey(alicePriv))
        assertArrayEquals(bobPubExpected, StealthCrypto.x25519PublicKey(bobPriv))
        assertArrayEquals(sharedExpected, StealthCrypto.x25519Agree(alicePriv, bobPubExpected))
        assertArrayEquals(sharedExpected, StealthCrypto.x25519Agree(bobPriv, alicePubExpected))

        val key = StealthCrypto.hkdfSha256(ByteArray(32), sharedExpected, "aether-test".encodeToByteArray(), 32)
        val nonce = ByteArray(12) { it.toByte() }
        val aad = "tls-record-hdr".encodeToByteArray()
        val pt = "Salam! 320 bps test".encodeToByteArray()
        val ct = StealthCrypto.chacha20Poly1305Seal(key, nonce, aad, pt)
        val opened = StealthCrypto.chacha20Poly1305Open(key, nonce, aad, ct)
        assertNotNull(opened)
        assertArrayEquals(pt, opened)
        // Tampered tag must fail authentication.
        ct[ct.lastIndex] = (ct.last().toInt() xor 0xFF).toByte()
        assertTrue(
            runCatching { StealthCrypto.chacha20Poly1305Open(key, nonce, aad, ct) }
                .exceptionOrNull() is javax.crypto.AEADBadTagException,
        )
    }

    @Test
    fun clientHelloPassesDpiAndCompactMssBudgetChecks() {
        val random = ByteArray(32) { (it + 1).toByte() }
        val sessionId = ByteArray(32) { (it + 33).toByte() }
        val (_, pub) = StealthCrypto.generateX25519KeyPair()
        val ch = JvmStealthSession.buildClientHello(random, sessionId, "www.cloudflare.com", pub)

        // Valid TLS 1.3 ClientHello record header (ContentType=0x16, LegacyVersion=0x0301, HandshakeType=0x01)
        assertEquals(0x16.toByte(), ch[0])
        assertEquals(0x03.toByte(), ch[1])
        assertEquals(0x01.toByte(), ch[2])
        assertEquals(0x01.toByte(), ch[5])
        // Fits in a single small TCP segment for 320 b/s cold start.
        assertTrue("ClientHello was ${ch.size} B, expected < 400 B", ch.size < 400)
        val ascii = ch.decodeToString()
        assertTrue(ascii.contains("www.cloudflare.com"))
        assertTrue(ascii.contains("http/1.1"))
        assertFalse(ascii.lowercase().contains("aether"))
        assertFalse(ascii.lowercase().contains("relay"))
    }

    @Test
    fun stealthModeFailsClosedAndNeverTouchesDirectTransportOrHttp() = runTest {
        val clock = FakeClock()
        val pool = BridgePool(clock, initialBridges = emptyList(), initialEnabled = true)
        val stealth = StealthConnector(pool, PinnedDohResolver(emptyList(), fallbackSystemDns = false))
        var directSocketTouched = false
        val directConnector = object : FrameConnector {
            override val kind: TransportKind = TransportKind.WEBSOCKET
            override suspend fun connect(bearerToken: String): FrameConnection {
                directSocketTouched = true
                return object : FrameConnection {
                    override val kind: TransportKind = TransportKind.WEBSOCKET
                    override val negotiatedProtocol: String = "ws"
                    override val incoming: ReceiveChannel<ByteArray> = Channel()
                    override val isOpen: Boolean = false
                    override suspend fun send(frame: ByteArray) = Unit
                    override fun close(reason: String) = Unit
                }
            }
        }
        val socket = AetherTransportSocket(
            primary = directConnector,
            fallback = directConnector,
            clock = clock,
            stealthConnector = stealth,
            useStealth = { pool.stealthEnabled },
        )
        val socketResult = runCatching { socket.connect("token") }
        assertTrue(socketResult.exceptionOrNull() is TransportUnavailableException)
        assertFalse("Direct relay socket must NEVER be touched in Stealth Mode", directSocketTouched)

        var directHttpTouched = false
        val http = StealthHttpClient(pool, stealth) {
            object : AetherHttpClient {
                override val engine: HttpEngineKind = HttpEngineKind.OKHTTP
                override suspend fun execute(request: HttpRequest): HttpResponse {
                    directHttpTouched = true
                    return HttpResponse(200, emptyMap(), ByteArray(0), "h2", engine)
                }
            }
        }
        val httpResult = runCatching { http.execute(HttpRequest("GET", "https://origin.example/v1/prekeys")) }
        assertTrue(httpResult.exceptionOrNull() is TransportUnavailableException)
        assertFalse("Direct HTTP client must NEVER be touched in Stealth Mode", directHttpTouched)
    }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private fun buildSyntheticDnsResponse(host: String, ipv4: ByteArray, ttl: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeShort(0) // ID
            writeShort(0x8180) // QR=1, RD=1, RA=1, RCODE=0
            writeShort(1) // QDCOUNT
            writeShort(1) // ANCOUNT
            writeShort(0)
            writeShort(0)
            for (label in host.split('.')) {
                val b = label.encodeToByteArray()
                writeByte(b.size)
                write(b)
            }
            writeByte(0)
            writeShort(1) // QTYPE A
            writeShort(1) // QCLASS IN
            // Answer using compression pointer to offset 12 (0xC00C)
            writeShort(0xC00C)
            writeShort(1) // TYPE A
            writeShort(1) // CLASS IN
            writeInt(ttl)
            writeShort(4)
            write(ipv4)
        }
        return out.toByteArray()
    }
}
