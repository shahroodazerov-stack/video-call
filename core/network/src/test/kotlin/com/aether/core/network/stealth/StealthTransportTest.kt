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

    @Test
    fun jvmStealthSessionCompletesRealityAndCdnWsRelayHttpSealedAndResume(): Unit = kotlinx.coroutines.runBlocking {
        runLoopbackBridgeScenario(BridgeMode.REALITY)
        runLoopbackBridgeScenario(BridgeMode.CDN_WS)
    }

    private suspend fun runLoopbackBridgeScenario(mode: BridgeMode) {
        val (serverStaticSk, serverStaticPub) = StealthCrypto.generateX25519KeyPair()
        val server = java.net.ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val originSid = ByteArray(16) { (0x40 + it).toByte() }
        val serverThread = Thread {
            repeat(3) {
                val sock = runCatching { server.accept() }.getOrNull() ?: return@repeat
                Thread { serveMockStealthConnection(sock, mode, serverStaticSk, originSid) }.start()
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val clock = FakeClock(1_750_000_000_000L)
            val pubB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(serverStaticPub)
            val desc = BridgeDescriptor(
                id = "loopback-${mode.name.lowercase()}",
                mode = mode,
                endpointHost = "127.0.0.1",
                port = server.localPort,
                coverSni = "cover.example.org",
                hostHeader = "edge.example.org",
                coverPath = "/api/v2/events",
                bridgePubkey = pubB64,
                shortId = "11223344",
                weight = 100,
            )
            val pool = BridgePool(clock, initialBridges = emptyList(), initialEnabled = true)
            pool.importBridgeUri(desc.toUri())
            pool.setForegroundKeepalive(true)
            pool.setUnauthenticatedSealedSender(true)
            val doh = PinnedDohResolver(emptyList(), fallbackSystemDns = false)
            val connector = StealthConnector(pool, doh, nowSeconds = { 1_750_000_000L }, bucketPadding = true)

            // 1. Ephemeral tunneled HTTP via StealthHttpClient before relay is open.
            val httpClient = StealthHttpClient(pool, connector) { error("direct fallback must not run") }
            val ephemeralResp = httpClient.execute(
                HttpRequest(
                    method = "POST",
                    url = "https://origin.internal/v1/auth/anonymous/challenge?x=1",
                    headers = mapOf("X-Test" to "1"),
                    body = "{}".encodeToByteArray(),
                    contentType = "application/json",
                ),
            )
            assertEquals(200, ephemeralResp.code)
            assertEquals("ok-http", ephemeralResp.body.decodeToString())
            assertEquals("stealth-mux", ephemeralResp.protocol)

            // 2. Open persistent stealth relay session.
            val conn1 = connector.connect("valid-token")
            assertTrue(conn1.isOpen)
            assertFalse(conn1.resumed)
            assertEquals(if (mode == BridgeMode.REALITY) "tls1.3-reality" else "tls1.3-cdn-ws", conn1.negotiatedProtocol)

            // Bidirectional relay frames + bucketed padding.
            val payload = ByteArray(150) { (it + 7).toByte() }
            conn1.send(payload)
            val echoed = conn1.incoming.receive()
            assertArrayEquals(payload, echoed)

            // Unauthenticated sealed sender over active stealth tunnel.
            val sealedRes = connector.sendUnauthenticatedSealed(ByteArray(32) { 0x33 }, "sealed-env".encodeToByteArray())
            assertTrue(sealedRes.accepted)
            assertEquals(202, sealedRes.status)

            // Tunneled HTTP over active stealth tunnel.
            val liveHttp = httpClient.execute(HttpRequest("GET", "https://origin.internal/healthz"))
            assertEquals(200, liveHttp.code)
            assertEquals("ok-http", liveHttp.body.decodeToString())

            // 3. Close connection (simulate blackout) and reconnect -> resumes exact origin session!
            conn1.close("blackout")
            val conn2 = connector.connect("valid-token")
            assertTrue("second connection must resume origin session", conn2.resumed)
            conn2.close("done")
            connector.resetResumeState()

            // Remove bridge & exercise BridgePool cleanup + PinnedDohResolver cache/IPv6.
            pool.removeBridge(desc.id)
            assertTrue(pool.state.value.bridges.isEmpty())
            assertEquals(listOf(InetAddress.getByName("::1")), doh.lookup("::1"))
            doh.clearCache()
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun serveMockStealthConnection(
        sock: java.net.Socket,
        mode: BridgeMode,
        serverStaticSk: ByteArray,
        originSid: ByteArray,
    ) {
        sock.use { s ->
            val input = java.io.DataInputStream(s.getInputStream())
            val output = DataOutputStream(s.getOutputStream())
            if (mode == BridgeMode.CDN_WS) {
                val head = ByteArrayOutputStream()
                var state = 0
                while (state < 4) {
                    val b = input.readUnsignedByte()
                    head.write(b)
                    state = when {
                        state == 0 && b == '\r'.code -> 1
                        state == 1 && b == '\n'.code -> 2
                        state == 2 && b == '\r'.code -> 3
                        state == 3 && b == '\n'.code -> 4
                        b == '\r'.code -> 1
                        else -> 0
                    }
                }
                output.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: dummy\r\n\r\n"
                        ).encodeToByteArray(),
                )
                output.flush()
            }

            val wsIn = ByteArrayOutputStream()
            var wsOff = 0
            fun readWire(n: Int): ByteArray {
                if (mode == BridgeMode.REALITY) return ByteArray(n).also { input.readFully(it) }
                while (wsIn.size() - wsOff < n) {
                    input.readUnsignedByte()
                    val b1 = input.readUnsignedByte()
                    val masked = (b1 and 0x80) != 0
                    val len = when (val l = b1 and 0x7F) {
                        126 -> input.readUnsignedShort()
                        127 -> input.readLong().toInt()
                        else -> l
                    }
                    val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
                    val data = ByteArray(len).also { input.readFully(it) }
                    if (mask != null) {
                        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                    wsIn.write(data)
                }
                val all = wsIn.toByteArray()
                val outSlice = all.copyOfRange(wsOff, wsOff + n)
                wsOff += n
                if (wsOff >= all.size) {
                    wsIn.reset()
                    wsOff = 0
                }
                return outSlice
            }
            fun writeWire(bytes: ByteArray) {
                if (mode == BridgeMode.REALITY) {
                    output.write(bytes)
                } else {
                    output.writeByte(0x82)
                    if (bytes.size < 126) {
                        output.writeByte(bytes.size)
                    } else {
                        output.writeByte(126)
                        output.writeShort(bytes.size)
                    }
                    output.write(bytes)
                }
                output.flush()
            }

            // Read ClientHello TLS record
            val chHdr = readWire(5)
            val chLen = ((chHdr[3].toInt() and 0xFF) shl 8) or (chHdr[4].toInt() and 0xFF)
            val clientHello = chHdr + readWire(chLen)
            val buf = java.nio.ByteBuffer.wrap(clientHello, 5, chLen)
            buf.position(buf.position() + 4 + 2 + 32) // hs hdr + ver + random
            val sidLen = buf.get().toInt() and 0xFF
            val clientSessionId = ByteArray(sidLen).also { buf.get(it) }
            val cipherLen = buf.short.toInt() and 0xFFFF
            buf.position(buf.position() + cipherLen)
            val compLen = buf.get().toInt() and 0xFF
            buf.position(buf.position() + compLen)
            val extsLen = buf.short.toInt() and 0xFFFF
            val extsEnd = buf.position() + extsLen
            var clientEphPub = ByteArray(32)
            while (buf.position() < extsEnd) {
                val t = buf.short.toInt() and 0xFFFF
                val l = buf.short.toInt() and 0xFFFF
                val next = buf.position() + l
                if (t == 0x0033 && l == 38) {
                    buf.short // client_shares list length (36)
                    buf.short // group X25519 (0x001D)
                    buf.short // key length (32)
                    clientEphPub = ByteArray(32).also { buf.get(it) }
                }
                buf.position(next)
            }

            // Build ServerHello with X25519 key_share
            val (srvEphSk, srvEphPub) = StealthCrypto.generateX25519KeyPair()
            val shBody = ByteArrayOutputStream()
            DataOutputStream(shBody).apply {
                writeShort(0x0303)
                write(ByteArray(32) { 0x5A })
                writeByte(32)
                write(clientSessionId)
                writeShort(0x1303)
                writeByte(0)
                writeShort(40)
                writeShort(0x0033)
                writeShort(36)
                writeShort(0x001D)
                writeShort(32)
                write(srvEphPub)
            }
            val shBytes = shBody.toByteArray()
            val shRec = ByteArrayOutputStream()
            DataOutputStream(shRec).apply {
                writeByte(0x16)
                writeShort(0x0303)
                writeShort(4 + shBytes.size)
                writeByte(0x02)
                writeByte(0)
                writeShort(shBytes.size)
                write(shBytes)
            }
            val serverHello = shRec.toByteArray()
            writeWire(serverHello)
            // Send dummy TLS ChangeCipherSpec record to cover CCS skipping branch
            writeWire(byteArrayOf(0x14, 0x03, 0x03, 0x00, 0x01, 0x01))

            val staticShared = requireNotNull(StealthCrypto.x25519Agree(serverStaticSk, clientEphPub))
            val ephShared = requireNotNull(StealthCrypto.x25519Agree(srvEphSk, clientEphPub))
            val transcript = java.security.MessageDigest.getInstance("SHA-256").run {
                update(clientHello)
                update(serverHello)
                digest()
            }
            val material = StealthCrypto.hkdfSha256(
                salt = transcript,
                ikm = staticShared + ephShared,
                info = "aether-reality-session-v1".encodeToByteArray(),
                length = 88,
            )
            val c2sKey = material.copyOfRange(0, 32)
            val s2cKey = material.copyOfRange(32, 64)
            val c2sIv = material.copyOfRange(64, 76)
            val s2cIv = material.copyOfRange(76, 88)

            // Send ServerConfirm (s2c seq 0)
            val confirmPlain = ByteArray(19).apply {
                this[0] = 1
                this[1] = 5
                System.arraycopy(originSid, 0, this, 2, 16)
                this[18] = 0x17
            }
            val confirmCtLen = confirmPlain.size + 16
            val confirmHdr = byteArrayOf(0x17, 0x03, 0x03, (confirmCtLen ushr 8).toByte(), confirmCtLen.toByte())
            val confirmCt = StealthCrypto.chacha20Poly1305Seal(s2cKey, StealthCrypto.makeRecordNonce(s2cIv, 0L), confirmHdr, confirmPlain)
            writeWire(confirmHdr + confirmCt)

            var c2sSeq = 0L
            var s2cSeq = 1L
            fun sendServerMux(kind: Int, seq: Int, ack: Int, payload: ByteArray) {
                val mux = java.nio.ByteBuffer.allocate(9 + payload.size)
                    .put(kind.toByte())
                    .putInt(seq)
                    .putInt(ack)
                    .put(payload)
                    .array()
                val plain = ByteArray(2 + mux.size + 1)
                plain[0] = (mux.size ushr 8).toByte()
                plain[1] = mux.size.toByte()
                System.arraycopy(mux, 0, plain, 2, mux.size)
                plain[plain.lastIndex] = 0x17
                val ctLen = plain.size + 16
                val hdr = byteArrayOf(0x17, 0x03, 0x03, (ctLen ushr 8).toByte(), ctLen.toByte())
                val ct = StealthCrypto.chacha20Poly1305Seal(s2cKey, StealthCrypto.makeRecordNonce(s2cIv, s2cSeq++), hdr, plain)
                writeWire(hdr + ct)
            }

            var outRelaySeq = 0
            while (true) {
                val hdr = runCatching { readWire(5) }.getOrNull() ?: break
                val ctLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                val ct = readWire(ctLen)
                val plain = StealthCrypto.chacha20Poly1305Open(c2sKey, StealthCrypto.makeRecordNonce(c2sIv, c2sSeq++), hdr, ct)
                val dataLen = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
                val mux = java.nio.ByteBuffer.wrap(plain, 2, dataLen)
                val kind = mux.get().toInt() and 0xFF
                val seq = mux.int
                mux.int // ack
                val payload = ByteArray(dataLen - 9).also { mux.get(it) }
                when (kind) {
                    0x01 -> { // MUX_RELAY_OPEN
                        val resp = ByteArray(18)
                        resp[0] = 0
                        resp[1] = 200.toByte()
                        System.arraycopy(originSid, 0, resp, 2, 16)
                        sendServerMux(0x02, 0, 0, resp)
                        // Also send a ping to exercise MUX_PING -> MUX_PONG
                        sendServerMux(0x0C, 0, 0, byteArrayOf(1, 2))
                    }
                    0x03 -> { // MUX_RELAY_DATA -> echo back
                        outRelaySeq++
                        sendServerMux(0x03, outRelaySeq, seq, payload)
                    }
                    0x04 -> { // MUX_UNAUTH_SEALED_REQ
                        val reqId = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        val resp = java.nio.ByteBuffer.allocate(4).putShort(reqId.toShort()).putShort(202).array()
                        sendServerMux(0x05, 0, 0, resp)
                    }
                    0x06 -> { // MUX_HTTP_REQ
                        val reqId = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        val body = "ok-http".encodeToByteArray()
                        val out = ByteArrayOutputStream()
                        DataOutputStream(out).apply {
                            writeShort(reqId)
                            writeShort(200)
                            writeByte(1)
                            val hk = "x-bridge".encodeToByteArray()
                            val hv = "1".encodeToByteArray()
                            writeByte(hk.size)
                            write(hk)
                            writeShort(hv.size)
                            write(hv)
                            write(body)
                        }
                        sendServerMux(0x07, 0, 0, out.toByteArray())
                    }
                    0x09 -> { // MUX_RESUME_REQ
                        val resp = java.nio.ByteBuffer.allocate(5).put(1.toByte()).putInt(1).array()
                        sendServerMux(0x0A, 0, 0, resp)
                    }
                }
            }
        }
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
