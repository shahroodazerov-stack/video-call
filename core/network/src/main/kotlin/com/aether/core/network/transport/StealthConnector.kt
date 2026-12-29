package com.aether.core.network.transport

import androidx.annotation.Keep
import com.aether.core.common.log.SafeLogger
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.stealth.BridgeDescriptor
import com.aether.core.network.stealth.BridgeMode
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.stealth.CallMediaPacket
import com.aether.core.network.stealth.PinnedDohResolver
import com.aether.core.network.stealth.StealthCallChannel
import com.aether.core.network.stealth.StealthCrypto
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Native JNI bridge into Rust `aether-stealth` (bundled in `libaether_h3.so` when packaged).
 * When the native `.so` is absent (JVM tests, ARMv7), [StealthConnector] transparently uses
 * [JvmStealthSession], which speaks the exact byte-for-byte REALITY TLS 1.3 + CDN WS + ResumableMux protocol.
 */
@Keep
internal object StealthBridge {
    external fun connect(
        id: Long,
        descriptorUri: String,
        resolvedAddr: String,
        bearerToken: String,
        resumeSessionId: ByteArray?,
        lastRxSeq: Int,
        callback: Any,
    ): Int

    external fun write(id: Long, data: ByteArray): Boolean
    external fun sendUnauthSealed(id: Long, reqId: Int, accessKey: ByteArray, envelope: ByteArray): Boolean
    external fun httpRequest(id: Long, reqId: Int, method: String, path: String, headersJson: String, body: ByteArray?): Boolean
    external fun stop(id: Long)
}

/** Result of submitting a 1:1 sealed-sender envelope over the unauthenticated stealth channel. */
data class SealedSubmitResult(val status: Int) {
    val accepted: Boolean get() = status in 200..299
}

/**
 * Dual-mode stealth TCP/443 connector (REALITY TLS 1.3 + CDN WebSocket fronting) with:
 *  - Zero plaintext origin DNS / SNI / ALPN leakage (resolves exclusively via [PinnedDohResolver] or pinned IP)
 *  - Multi-bridge failover via [BridgePool]
 *  - Mid-stream blackout resumption across TCP drops and bridge switches via `(originSessionId, lastRxSeq)`
 *  - Multiplexed unauthenticated sealed-sender submission (`POST /v1/messages/sealed` without Authorization)
 *  - Multiplexed REST/media HTTP proxying ([StealthHttpClient]) so zero non-stealth sockets leave the device
 *  - Ephemeral drop-stale real-time call channel (`MuxKind::CallMedia`, [StealthCallChannel]).
 */
class StealthConnector(
    private val pool: BridgePool,
    private val doh: PinnedDohResolver = PinnedDohResolver(),
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val bucketPadding: Boolean = true,
) : FrameConnector, StealthCallChannel {
    override val kind: TransportKind = TransportKind.WEBSOCKET

    private val incomingCallFlow = MutableSharedFlow<CallMediaPacket>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingPackets: Flow<CallMediaPacket> = incomingCallFlow.asSharedFlow()

    @Volatile
    private var activeSession: JvmStealthSession? = null

    @Volatile
    private var lastOriginSessionId: ByteArray? = null

    @Volatile
    private var lastRxSeq: Int = 0

    override suspend fun connect(bearerToken: String): FrameConnection {
        val tried = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (true) {
            val bridge = pool.selectNext(excludeIds = tried)
                ?: throw TransportUnavailableException("no stealth bridges available", lastError)
            tried += bridge.id
            val startMs = System.currentTimeMillis()
            try {
                val resolvedIp = resolveBridgeIp(bridge)
                val session = JvmStealthSession(
                    descriptor = bridge,
                    resolvedIp = resolvedIp,
                    socketFactory = socketFactory,
                    nowSeconds = nowSeconds,
                    bucketPadding = bucketPadding,
                    onProgress = { sid, rxSeq ->
                        lastOriginSessionId = sid
                        lastRxSeq = rxSeq
                    },
                    onCallMedia = { raw ->
                        runCatching { CallMediaPacket.decode(raw) }.onSuccess { pkt ->
                            incomingCallFlow.tryEmit(pkt)
                        }
                    },
                )
                session.open(
                    bearerToken = bearerToken,
                    resumeSessionId = lastOriginSessionId,
                    resumeLastRxSeq = lastRxSeq,
                )
                activeSession = session
                pool.recordSuccess(bridge.id, System.currentTimeMillis() - startMs)
                return session
            } catch (e: TransportUnauthorizedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                pool.recordFailure(bridge.id)
                SafeLogger.w(TAG) { "stealth bridge ${bridge.id} failed (${e.javaClass.simpleName}); failing over" }
            }
        }
    }

    override suspend fun sendPacket(packet: CallMediaPacket): Boolean {
        val live = activeSession?.takeIf { it.isOpen } ?: return false
        return live.sendCallMedia(packet.encode())
    }

    /** Submits a 1:1 `UNIDENTIFIED_SENDER` envelope over the unauthenticated stealth channel (no Bearer token). */
    suspend fun sendUnauthenticatedSealed(accessKey: ByteArray, protobufEnvelope: ByteArray): SealedSubmitResult {
        val live = activeSession?.takeIf { it.isOpen }
        if (live != null) {
            return live.sendUnauthSealed(accessKey, protobufEnvelope)
        }
        val bridge = pool.selectNext() ?: throw TransportUnavailableException("no stealth bridge for sealed send")
        val resolvedIp = resolveBridgeIp(bridge)
        val ephemeral = JvmStealthSession(bridge, resolvedIp, socketFactory, nowSeconds, bucketPadding, { _, _ -> })
        return try {
            ephemeral.open(bearerToken = null, resumeSessionId = null, resumeLastRxSeq = 0)
            ephemeral.sendUnauthSealed(accessKey, protobufEnvelope)
        } finally {
            ephemeral.close("sealed send complete")
        }
    }

    /** Executes an HTTP request (REST, auth, prekeys, media) tunneled over the active stealth bridge. */
    suspend fun executeTunneledHttp(request: HttpRequest): HttpResponse {
        val live = activeSession?.takeIf { it.isOpen }
        if (live != null) {
            return live.executeHttp(request)
        }
        val bridge = pool.selectNext() ?: throw TransportUnavailableException("no stealth bridge for http")
        val resolvedIp = resolveBridgeIp(bridge)
        val ephemeral = JvmStealthSession(bridge, resolvedIp, socketFactory, nowSeconds, bucketPadding, { _, _ -> })
        return try {
            ephemeral.open(bearerToken = null, resumeSessionId = null, resumeLastRxSeq = 0)
            ephemeral.executeHttp(request)
        } finally {
            ephemeral.close("tunneled http complete")
        }
    }

    fun resetResumeState() {
        lastOriginSessionId = null
        lastRxSeq = 0
    }

    private suspend fun resolveBridgeIp(bridge: BridgeDescriptor): String = withContext(Dispatchers.IO) {
        bridge.pinnedInetAddressOrNull()?.hostAddress
            ?: doh.lookup(bridge.endpointHost).firstOrNull()?.hostAddress
            ?: throw TransportUnavailableException("could not resolve bridge via pinned DoH")
    }

    private companion object {
        const val TAG = "StealthConnector"
    }
}

/** Routes all REST/prekey/media HTTP calls through [StealthConnector] whenever Stealth Mode is active. */
class StealthHttpClient(
    private val pool: BridgePool,
    private val connector: StealthConnector,
    private val directFallback: suspend () -> AetherHttpClient,
) : AetherHttpClient {
    override val engine: HttpEngineKind = HttpEngineKind.OKHTTP

    override suspend fun execute(request: HttpRequest): HttpResponse =
        if (pool.stealthEnabled) {
            connector.executeTunneledHttp(request)
        } else {
            directFallback().execute(request)
        }
}

/**
 * Pure-JVM implementation of Aether's REALITY TLS 1.3 + CDN WebSocket + ResumableMux session,
 * byte-for-byte compatible with Rust `aether-stealth` and `aether-server`'s `bridge.rs`.
 */
internal class JvmStealthSession(
    private val descriptor: BridgeDescriptor,
    private val resolvedIp: String,
    private val socketFactory: SocketFactory,
    private val nowSeconds: () -> Long,
    private val bucketPadding: Boolean,
    private val onProgress: (originSessionId: ByteArray, lastRxSeq: Int) -> Unit,
    private val onCallMedia: (ByteArray) -> Unit = {},
) : FrameConnection {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val incomingChannel = Channel<ByteArray>(128)
    private val outboundQueue = Channel<ByteArray>(32)
    private val nextReqId = AtomicInteger(1)
    private val nextSeq = AtomicInteger(0)
    private val rxSeq = AtomicInteger(0)
    private val pendingSealed = ConcurrentHashMap<Int, CompletableDeferred<SealedSubmitResult>>()
    private val pendingHttp = ConcurrentHashMap<Int, CompletableDeferred<HttpResponse>>()
    private val writeLock = Any()

    private var socket: Socket? = null
    private var reader: DataInputStream? = null
    private var writer: DataOutputStream? = null
    private var txKey: ByteArray = ByteArray(0)
    private var rxKey: ByteArray = ByteArray(0)
    private var txIv: ByteArray = ByteArray(0)
    private var rxIv: ByteArray = ByteArray(0)
    private val txRecSeq = AtomicLong(0)
    private val rxRecSeq = AtomicLong(0)
    private var originSessionId: ByteArray = ByteArray(16)
    @Volatile
    private var sessionResumed: Boolean = false

    override val kind: TransportKind = TransportKind.WEBSOCKET
    override val negotiatedProtocol: String
        get() = if (descriptor.mode == BridgeMode.REALITY) "tls1.3-reality" else "tls1.3-cdn-ws"
    override val resumed: Boolean get() = sessionResumed
    override val incoming: ReceiveChannel<ByteArray> get() = incomingChannel
    override val isOpen: Boolean get() = !closed.get()

    suspend fun open(bearerToken: String?, resumeSessionId: ByteArray?, resumeLastRxSeq: Int) = withContext(Dispatchers.IO) {
        val raw = socketFactory.createSocket()
        raw.tcpNoDelay = true
        raw.soTimeout = HANDSHAKE_TIMEOUT_MS
        raw.connect(InetSocketAddress(resolvedIp, descriptor.port), CONNECT_TIMEOUT_MS)
        socket = raw
        val rawIn = DataInputStream(raw.getInputStream())
        val rawOut = DataOutputStream(raw.getOutputStream())
        reader = rawIn
        writer = rawOut

        if (descriptor.mode == BridgeMode.CDN_WS) {
            performCdnWsUpgrade(rawIn, rawOut)
        }
        performRealityHandshake(rawIn, rawOut, resumeSessionId)

        var resumedNow = false
        if (resumeSessionId != null && resumeSessionId.size == 16) {
            val payload = ByteBuffer.allocate(20).put(resumeSessionId).putInt(resumeLastRxSeq).array()
            sendMuxFrame(MUX_RESUME_REQ, 0, resumeLastRxSeq, payload)
            val resp = recvMuxFrame() ?: throw TransportException("eof awaiting resume response")
            if (resp.kind == MUX_RESUME_RESP && resp.payload.size >= 5 && resp.payload[0].toInt() != 0) {
                originSessionId = resumeSessionId.copyOf()
                rxSeq.set(resumeLastRxSeq)
                resumedNow = true
            }
        }
        sessionResumed = resumedNow
        if (!resumedNow && bearerToken != null) {
            sendMuxFrame(MUX_RELAY_OPEN, 0, 0, "Bearer $bearerToken".encodeToByteArray())
            val resp = recvMuxFrame() ?: throw TransportException("eof awaiting relay open")
            if (resp.kind != MUX_RELAY_OPEN_RESP || resp.payload.size < 2) {
                throw TransportException("invalid RelayOpenResp")
            }
            val status = ((resp.payload[0].toInt() and 0xFF) shl 8) or (resp.payload[1].toInt() and 0xFF)
            if (status == 401) throw TransportUnauthorizedException("relay rejected bearer token")
            if (status != 200) throw TransportException("relay refused connection ($status)")
            if (resp.payload.size >= 18) {
                originSessionId = resp.payload.copyOfRange(2, 18)
            }
            onProgress(originSessionId.copyOf(), 0)
        }

        raw.soTimeout = 0
        startPumps()
    }

    override suspend fun send(frame: ByteArray) {
        require(frame.size in 1..RelayProtocol.MAX_FRAME_SIZE)
        if (!isOpen) throw TransportException("stealth session closed")
        val seq = nextSeq.incrementAndGet()
        val lengthPrefixed = com.aether.core.network.codec.WireFrameCodec.lengthPrefix(frame)
        withContext(Dispatchers.IO) {
            sendMuxFrame(MUX_RELAY_DATA, seq, rxSeq.get(), lengthPrefixed)
        }
    }

    suspend fun sendUnauthSealed(accessKey: ByteArray, protobufEnvelope: ByteArray): SealedSubmitResult {
        require(accessKey.size <= 255)
        val reqId = nextReqId.getAndIncrement() and 0xFFFF
        val deferred = CompletableDeferred<SealedSubmitResult>()
        pendingSealed[reqId] = deferred
        val payload = ByteBuffer.allocate(3 + accessKey.size + protobufEnvelope.size)
            .putShort(reqId.toShort())
            .put(accessKey.size.toByte())
            .put(accessKey)
            .put(protobufEnvelope)
            .array()
        withContext(Dispatchers.IO) {
            sendMuxFrame(MUX_UNAUTH_SEALED_REQ, 0, rxSeq.get(), payload)
        }
        return withTimeout(RPC_TIMEOUT_MS) { deferred.await() }
    }

    suspend fun executeHttp(request: HttpRequest): HttpResponse {
        val reqId = nextReqId.getAndIncrement() and 0xFFFF
        val deferred = CompletableDeferred<HttpResponse>()
        pendingHttp[reqId] = deferred
        val uri = URI(request.url)
        val path = buildString {
            append(uri.rawPath.ifEmpty { "/" })
            uri.rawQuery?.let { append('?').append(it) }
        }
        val headers = buildList {
            request.headers.forEach { (k, v) -> add(k to v) }
            request.contentType?.let { ct ->
                if (request.headers.keys.none { it.equals("content-type", ignoreCase = true) }) {
                    add("content-type" to ct)
                }
            }
        }
        val encoded = encodeTunneledHttpRequest(reqId, request.method, path, headers, request.body ?: ByteArray(0))
        withContext(Dispatchers.IO) {
            sendMuxFrame(MUX_HTTP_REQ, 0, rxSeq.get(), encoded)
        }
        return withTimeout(RPC_TIMEOUT_MS) { deferred.await() }
    }

    suspend fun sendCallMedia(payload: ByteArray): Boolean {
        if (!isOpen) return false
        return runCatching {
            withContext(Dispatchers.IO) {
                sendMuxFrame(MUX_CALL_MEDIA, 0, rxSeq.get(), payload)
            }
            true
        }.getOrDefault(false)
    }

    override fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        val err = TransportException("stealth closed: $reason")
        pendingSealed.values.forEach { it.completeExceptionally(err) }
        pendingSealed.clear()
        pendingHttp.values.forEach { it.completeExceptionally(err) }
        pendingHttp.clear()
        outboundQueue.close()
        incomingChannel.close()
        scope.cancel()
        runCatching { socket?.close() }
        txKey.fill(0)
        rxKey.fill(0)
    }

    private fun startPumps() {
        val frameDecoder = com.aether.core.network.codec.LengthPrefixedReader(RelayProtocol.MAX_FRAME_SIZE)
        scope.launch {
            try {
                while (isOpen) {
                    val mux = recvMuxFrame() ?: break
                    when (mux.kind) {
                        MUX_RELAY_DATA -> {
                            if (mux.seq == 0 || mux.seq > rxSeq.get()) {
                                if (mux.seq > 0) {
                                    rxSeq.set(mux.seq)
                                    onProgress(originSessionId.copyOf(), mux.seq)
                                }
                                frameDecoder.feed(mux.payload).forEach { frame ->
                                    incomingChannel.send(frame)
                                }
                            }
                        }
                        MUX_CALL_MEDIA -> onCallMedia(mux.payload)
                        MUX_UNAUTH_SEALED_RESP -> if (mux.payload.size >= 4) {
                            val reqId = readU16(mux.payload, 0)
                            val status = readU16(mux.payload, 2)
                            pendingSealed.remove(reqId)?.complete(SealedSubmitResult(status))
                        }
                        MUX_HTTP_RESP -> {
                            val (reqId, response) = decodeTunneledHttpResponse(mux.payload)
                            pendingHttp.remove(reqId)?.complete(response)
                        }
                        MUX_PING -> sendMuxFrame(MUX_PONG, 0, rxSeq.get(), mux.payload)
                    }
                }
            } catch (e: IOException) {
                incomingChannel.close(TransportException("stealth read stopped", e))
            } finally {
                close("reader ended")
            }
        }
    }

    private fun performCdnWsUpgrade(input: DataInputStream, output: DataOutputStream) {
        val wsKey = Base64.getEncoder().encodeToString(StealthCrypto.randomBytes(16))
        val path = descriptor.coverPath ?: BridgeDescriptor.DEFAULT_COVER_PATH
        val host = descriptor.hostHeader ?: descriptor.coverSni
        val req = "GET $path HTTP/1.1\r\n" +
            "Host: $host\r\n" +
            "User-Agent: $BROWSER_UA\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $wsKey\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        output.write(req.encodeToByteArray())
        output.flush()
        val head = readHttpHead(input)
        if (!head.startsWith("HTTP/1.1 101 ")) throw TransportUnauthorizedException("CDN WebSocket upgrade refused")
    }

    private fun performRealityHandshake(input: DataInputStream, output: DataOutputStream, resumeSessionId: ByteArray?) {
        val (clientEphSk, clientEphPub) = StealthCrypto.generateX25519KeyPair()
        val clientRandom = StealthCrypto.randomBytes(32)
        val staticShared = StealthCrypto.x25519Agree(clientEphSk, descriptor.pubkeyBytes())
            ?: throw TransportException("weak bridge key")
        val authKey = StealthCrypto.hkdfSha256(
            salt = clientRandom.copyOfRange(0, 16),
            ikm = staticShared,
            info = "aether-reality-auth-v1".encodeToByteArray(),
            length = 32,
        )
        val now = nowSeconds()
        val flags = (FLAG_COMPACT_WIRE or if (bucketPadding) FLAG_BUCKET_PADDING else 0).toByte()
        val authPlain = ByteBuffer.allocate(16)
            .put(PROTOCOL_VERSION)
            .put(flags)
            .put(descriptor.shortIdBytes())
            .putInt(now.toInt())
            .put(resumeSessionId?.copyOfRange(0, 6) ?: ByteArray(6))
            .array()
        val sessionId = StealthCrypto.chacha20Poly1305Seal(
            key = authKey,
            nonce = clientRandom.copyOfRange(16, 28),
            aad = descriptor.coverSni.encodeToByteArray(),
            plaintext = authPlain,
        )
        authKey.fill(0)

        val clientHello = buildClientHello(clientRandom, sessionId, descriptor.coverSni, clientEphPub)
        writeWireBytes(output, clientHello)

        val serverHello = readTlsRecord(input, TLS_HANDSHAKE, 2048)
        val serverEphPub = parseServerHello(serverHello, sessionId)

        var nextHdr = readWireExact(input, 5)
        if (nextHdr[0].toInt() == TLS_CCS) {
            val ccsLen = readU16(nextHdr, 3)
            readWireExact(input, ccsLen)
            nextHdr = readWireExact(input, 5)
        }
        if (nextHdr[0].toInt() != TLS_APP_DATA) throw TransportException("expected ServerConfirm ApplicationData")
        val confirmLen = readU16(nextHdr, 3)
        val confirmCt = readWireExact(input, confirmLen)

        val ephShared = StealthCrypto.x25519Agree(clientEphSk, serverEphPub)
            ?: throw TransportException("weak server ephemeral key")
        clientEphSk.fill(0)

        val transcript = MessageDigest.getInstance("SHA-256").run {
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
        staticShared.fill(0)
        ephShared.fill(0)

        txKey = material.copyOfRange(0, 32)
        rxKey = material.copyOfRange(32, 64)
        txIv = material.copyOfRange(64, 76)
        rxIv = material.copyOfRange(76, 88)
        material.fill(0)

        val confirmPlain = StealthCrypto.chacha20Poly1305Open(
            key = rxKey,
            nonce = StealthCrypto.makeRecordNonce(rxIv, 0L),
            aad = nextHdr,
            ciphertextAndTag = confirmCt,
        )
        if (confirmPlain.size < 19 || confirmPlain[0] != PROTOCOL_VERSION) {
            throw TransportException("invalid ServerConfirm")
        }
        originSessionId = confirmPlain.copyOfRange(2, 18)
        txRecSeq.set(0)
        rxRecSeq.set(1)
    }

    private fun sendMuxFrame(kind: Int, seq: Int, ack: Int, payload: ByteArray) {
        val out = writer ?: throw TransportException("stealth writer unavailable")
        val mux = ByteBuffer.allocate(9 + payload.size)
            .put(kind.toByte())
            .putInt(seq)
            .putInt(ack)
            .put(payload)
            .array()
        synchronized(writeLock) {
            val rawLen = 2 + mux.size + 1
            val paddedLen = if (bucketPadding) bucketSize(rawLen) else rawLen
            val plain = ByteArray(paddedLen)
            plain[0] = ((mux.size ushr 8) and 0xFF).toByte()
            plain[1] = (mux.size and 0xFF).toByte()
            System.arraycopy(mux, 0, plain, 2, mux.size)
            plain[paddedLen - 1] = TLS_APP_DATA.toByte()

            val ctLen = paddedLen + StealthCrypto.TAG_LEN
            val hdr = byteArrayOf(TLS_APP_DATA.toByte(), 0x03, 0x03, ((ctLen ushr 8) and 0xFF).toByte(), (ctLen and 0xFF).toByte())
            val nonce = StealthCrypto.makeRecordNonce(txIv, txRecSeq.getAndIncrement())
            val ct = StealthCrypto.chacha20Poly1305Seal(txKey, nonce, hdr, plain)
            writeWireBytes(out, hdr + ct)
        }
    }

    private data class DecodedMux(val kind: Int, val seq: Int, val ack: Int, val payload: ByteArray)

    private fun recvMuxFrame(): DecodedMux? {
        val input = reader ?: return null
        val hdr = try {
            readWireExact(input, 5)
        } catch (_: EOFException) {
            return null
        }
        if (hdr[0].toInt() != TLS_APP_DATA) throw IOException("unexpected TLS record type ${hdr[0]}")
        val ctLen = readU16(hdr, 3)
        val ct = readWireExact(input, ctLen)
        val nonce = StealthCrypto.makeRecordNonce(rxIv, rxRecSeq.getAndIncrement())
        val plain = StealthCrypto.chacha20Poly1305Open(rxKey, nonce, hdr, ct)
        if (plain.size < 3 || plain[plain.size - 1].toInt() != TLS_APP_DATA) throw IOException("bad inner trailer")
        val dataLen = readU16(plain, 0)
        if (dataLen < 9 || 2 + dataLen + 1 > plain.size) throw IOException("truncated mux frame")
        val mux = plain.copyOfRange(2, 2 + dataLen)
        val buf = ByteBuffer.wrap(mux)
        val kind = buf.get().toInt() and 0xFF
        val seq = buf.int
        val ack = buf.int
        val payload = ByteArray(mux.size - 9)
        buf.get(payload)
        return DecodedMux(kind, seq, ack, payload)
    }

    // Raw TCP or RFC 6455 masked binary WebSocket framing for CDN mode.
    private val wsBuffer = ByteArrayOutputStream()
    private var wsReadOffset = 0

    private fun writeWireBytes(out: DataOutputStream, bytes: ByteArray) {
        if (descriptor.mode == BridgeMode.REALITY) {
            out.write(bytes)
            out.flush()
        } else {
            val mask = StealthCrypto.randomBytes(4)
            out.writeByte(0x82)
            when {
                bytes.size < 126 -> out.writeByte(0x80 or bytes.size)
                bytes.size <= 65_535 -> {
                    out.writeByte(0x80 or 126)
                    out.writeShort(bytes.size)
                }
                else -> {
                    out.writeByte(0x80 or 127)
                    out.writeLong(bytes.size.toLong())
                }
            }
            out.write(mask)
            val masked = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor mask[i and 3].toInt()).toByte() }
            out.write(masked)
            out.flush()
        }
    }

    private fun readWireExact(input: DataInputStream, count: Int): ByteArray {
        if (descriptor.mode == BridgeMode.REALITY) {
            return ByteArray(count).also { input.readFully(it) }
        }
        while (wsBuffer.size() - wsReadOffset < count) {
            val b0 = input.readUnsignedByte()
            val b1 = input.readUnsignedByte()
            val opcode = b0 and 0x0F
            val len = when (val n = b1 and 0x7F) {
                126 -> input.readUnsignedShort()
                127 -> input.readLong().toInt()
                else -> n
            }
            val payload = ByteArray(len).also { input.readFully(it) }
            if (opcode == 0x08) throw EOFException("ws closed")
            if (opcode == 0x02 || opcode == 0x00) wsBuffer.write(payload)
        }
        val all = wsBuffer.toByteArray()
        val slice = all.copyOfRange(wsReadOffset, wsReadOffset + count)
        wsReadOffset += count
        if (wsReadOffset >= all.size) {
            wsBuffer.reset()
            wsReadOffset = 0
        }
        return slice
    }

    private fun readTlsRecord(input: DataInputStream, expectedType: Int, maxLen: Int): ByteArray {
        val hdr = readWireExact(input, 5)
        if (hdr[0].toInt() != expectedType) throw TransportException("unexpected TLS record ${hdr[0]}")
        val len = readU16(hdr, 3)
        if (len <= 0 || len + 5 > maxLen) throw TransportException("TLS record out of bounds")
        return hdr + readWireExact(input, len)
    }

    private fun readHttpHead(input: DataInputStream): String {
        val out = ByteArrayOutputStream(256)
        var state = 0
        while (out.size() < 4096) {
            val b = input.readUnsignedByte()
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray().decodeToString()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        throw TransportException("HTTP head too large")
    }

    companion object {
        private const val PROTOCOL_VERSION: Byte = 1
        private const val FLAG_COMPACT_WIRE = 1
        private const val FLAG_BUCKET_PADDING = 4
        private const val TLS_CCS = 0x14
        private const val TLS_HANDSHAKE = 0x16
        private const val TLS_APP_DATA = 0x17
        private const val MUX_RELAY_OPEN = 0x01
        private const val MUX_RELAY_OPEN_RESP = 0x02
        private const val MUX_RELAY_DATA = 0x03
        private const val MUX_UNAUTH_SEALED_REQ = 0x04
        private const val MUX_UNAUTH_SEALED_RESP = 0x05
        private const val MUX_HTTP_REQ = 0x06
        private const val MUX_HTTP_RESP = 0x07
        private const val MUX_RESUME_REQ = 0x09
        private const val MUX_RESUME_RESP = 0x0A
        private const val MUX_PING = 0x0C
        private const val MUX_PONG = 0x0D
        private const val MUX_CALL_MEDIA = 0x0E
        private const val CONNECT_TIMEOUT_MS = 90_000
        private const val HANDSHAKE_TIMEOUT_MS = 120_000
        private const val RPC_TIMEOUT_MS = 180_000L
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val SMALL_BUCKETS = intArrayOf(64, 128, 192, 256, 384, 512)

        internal fun bucketSize(rawLen: Int): Int {
            for (b in SMALL_BUCKETS) {
                if (rawLen <= b) return b
            }
            return (((rawLen + 63) / 64) * 64).coerceAtMost(15_803)
        }

        internal fun buildClientHello(
            clientRandom: ByteArray,
            sessionId: ByteArray,
            coverSni: String,
            clientEphPub: ByteArray,
        ): ByteArray {
            val exts = ByteArrayOutputStream(220)
            val extOut = DataOutputStream(exts)
            val sniBytes = coverSni.encodeToByteArray()

            // 1. SNI
            putExt(extOut, 0x0000) {
                writeShort(3 + sniBytes.size)
                writeByte(0)
                writeShort(sniBytes.size)
                write(sniBytes)
            }
            // 2. extended_master_secret
            putExt(extOut, 0x0017) {}
            // 3. renegotiation_info
            putExt(extOut, 0xFF01) { writeByte(0) }
            // 4. supported_groups
            putExt(extOut, 0x000A) {
                writeShort(6)
                writeShort(0x001D)
                writeShort(0x0017)
                writeShort(0x0018)
            }
            // 5. ec_point_formats
            putExt(extOut, 0x000B) {
                writeByte(1)
                writeByte(0)
            }
            // 6. ALPN: standard h2 + http/1.1 ONLY
            putExt(extOut, 0x0010) {
                writeShort(12)
                writeByte(2)
                write("h2".encodeToByteArray())
                writeByte(8)
                write("http/1.1".encodeToByteArray())
            }
            // 7. signature_algorithms
            putExt(extOut, 0x000D) {
                val sigs = intArrayOf(0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
                writeShort(sigs.size * 2)
                sigs.forEach { writeShort(it) }
            }
            // 8. supported_versions
            putExt(extOut, 0x002B) {
                writeByte(4)
                writeShort(0x0304)
                writeShort(0x0303)
            }
            // 9. psk_key_exchange_modes
            putExt(extOut, 0x002D) {
                writeByte(1)
                writeByte(1)
            }
            // 10. key_share (X25519)
            putExt(extOut, 0x0033) {
                writeShort(36)
                writeShort(0x001D)
                writeShort(32)
                write(clientEphPub)
            }

            val extBytes = exts.toByteArray()
            val ciphers = intArrayOf(0x1301, 0x1302, 0x1303, 0xC02B, 0xC02F, 0xCCA9, 0xCCA8, 0xC02C)
            val body = ByteArrayOutputStream(96 + extBytes.size)
            DataOutputStream(body).apply {
                writeShort(0x0303)
                write(clientRandom)
                writeByte(32)
                write(sessionId)
                writeShort(ciphers.size * 2)
                ciphers.forEach { writeShort(it) }
                writeByte(1)
                writeByte(0)
                writeShort(extBytes.size)
                write(extBytes)
            }
            val bodyBytes = body.toByteArray()
            val hsLen = bodyBytes.size
            val recLen = 4 + hsLen
            val rec = ByteArrayOutputStream(5 + recLen)
            DataOutputStream(rec).apply {
                writeByte(TLS_HANDSHAKE)
                writeShort(0x0301)
                writeShort(recLen)
                writeByte(0x01)
                writeByte((hsLen ushr 16) and 0xFF)
                writeByte((hsLen ushr 8) and 0xFF)
                writeByte(hsLen and 0xFF)
                write(bodyBytes)
            }
            return rec.toByteArray()
        }

        private fun putExt(out: DataOutputStream, type: Int, fill: DataOutputStream.() -> Unit) {
            val buf = ByteArrayOutputStream()
            DataOutputStream(buf).fill()
            val bytes = buf.toByteArray()
            out.writeShort(type)
            out.writeShort(bytes.size)
            out.write(bytes)
        }

        private fun parseServerHello(record: ByteArray, expectedSessionId: ByteArray): ByteArray {
            val buf = ByteBuffer.wrap(record, 5, record.size - 5)
            if ((buf.get().toInt() and 0xFF) != 0x02) throw TransportException("expected ServerHello")
            buf.get()
            buf.get()
            buf.get() // 24-bit len
            buf.short // legacy version
            buf.position(buf.position() + 32) // server random
            val sidLen = buf.get().toInt() and 0xFF
            if (sidLen != 32) throw TransportException("bad ServerHello session_id len")
            val sid = ByteArray(32).also { buf.get(it) }
            if (!sid.contentEquals(expectedSessionId)) throw TransportException("ServerHello session_id mismatch")
            buf.short // cipher
            buf.get() // comp
            val extsLen = buf.short.toInt() and 0xFFFF
            val end = buf.position() + extsLen
            var pub: ByteArray? = null
            while (buf.position() < end) {
                val extType = buf.short.toInt() and 0xFFFF
                val extLen = buf.short.toInt() and 0xFFFF
                val next = buf.position() + extLen
                if (extType == 0x0033 && extLen == 36) {
                    val group = buf.short.toInt() and 0xFFFF
                    val klen = buf.short.toInt() and 0xFFFF
                    if (group == 0x001D && klen == 32) {
                        pub = ByteArray(32).also { buf.get(it) }
                    }
                }
                buf.position(next)
            }
            return pub ?: throw TransportException("missing X25519 key_share in ServerHello")
        }

        private fun encodeTunneledHttpRequest(
            reqId: Int,
            method: String,
            path: String,
            headers: List<Pair<String, String>>,
            body: ByteArray,
        ): ByteArray {
            val out = ByteArrayOutputStream(64 + path.length + body.size)
            DataOutputStream(out).apply {
                writeShort(reqId)
                val m = method.encodeToByteArray()
                writeByte(m.size)
                write(m)
                val p = path.encodeToByteArray()
                writeShort(p.size)
                write(p)
                writeByte(headers.size)
                for ((k, v) in headers) {
                    val kb = k.encodeToByteArray()
                    val vb = v.encodeToByteArray()
                    writeByte(kb.size)
                    write(kb)
                    writeShort(vb.size)
                    write(vb)
                }
                write(body)
            }
            return out.toByteArray()
        }

        private fun decodeTunneledHttpResponse(bytes: ByteArray): Pair<Int, HttpResponse> {
            val buf = ByteBuffer.wrap(bytes)
            val reqId = buf.short.toInt() and 0xFFFF
            val status = buf.short.toInt() and 0xFFFF
            val hCount = buf.get().toInt() and 0xFF
            val headers = mutableMapOf<String, MutableList<String>>()
            repeat(hCount) {
                val kLen = buf.get().toInt() and 0xFF
                val k = ByteArray(kLen).also { buf.get(it) }.decodeToString()
                val vLen = buf.short.toInt() and 0xFFFF
                val v = ByteArray(vLen).also { buf.get(it) }.decodeToString()
                headers.getOrPut(k) { mutableListOf() }.add(v)
            }
            val body = ByteArray(buf.remaining()).also { buf.get(it) }
            return reqId to HttpResponse(
                code = status,
                headers = headers,
                body = body,
                protocol = "stealth-mux",
                engine = HttpEngineKind.OKHTTP,
            )
        }

        private fun readU16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }
}
