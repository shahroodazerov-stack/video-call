package com.aether.core.network.transport

import android.net.http.X509TrustManagerExtensions
import androidx.annotation.Keep
import com.aether.core.network.codec.LengthPrefixedReader
import com.aether.core.network.codec.WireFrameCodec
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.NetworkConfig
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Last native setup milestone in this process. Never retains host, identity or exception data. */
object NativeRelaySetup {
    @Volatile
    var stage: String = "unused"
        internal set

    @Volatile
    var result: Int? = null
        internal set
}

/** Present only in builds explicitly packaging the optional HTTP/3 client. */
internal class QuinnConnector(
    private val config: NetworkConfig,
    private val pins: CertificatePinningPolicy,
    override val kind: TransportKind = TransportKind.HTTP3_STREAM,
    reuseProbe: Boolean = false,
) : FrameConnector {
    private val ws = kind == TransportKind.WEBSOCKET
    // The local selector is consumed by JNI. HTTP upgrades always use WEBSOCKET_PATH.
    private val route = when {
        !ws -> RelayProtocol.STREAM_PATH
        reuseProbe -> "v1/relay/auto"
        else -> RelayProtocol.WEBSOCKET_PATH
    }
    private val url = URI(config.url(route))

    override suspend fun connect(bearerToken: String): FrameConnection =
        withTimeoutOrNull(if (ws) WS_SETUP_MS else SETUP_MS) {
            suspendCancellableCoroutine<FrameConnection> { cont ->
                val session = QuinnSession(ids.incrementAndGet(), url.host, pins, bearerToken, cont, kind)
                cont.invokeOnCancellation { session.close("cancelled") }
                workers.execute { session.run(url) }
            }
        } ?: throw TransportUnavailableException("native relay setup timed out")

    companion object {
        private const val WS_SETUP_MS = 480_000L
        private const val SETUP_MS = 90_000L
        private val ids = AtomicLong()
        private val workers = Executors.newFixedThreadPool(2) { r -> Thread(r, "aether-h3").apply { isDaemon = true } }
        val available: Boolean by lazy {
            try {
                System.loadLibrary("aether_h3")
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }
    }
}

@Keep
internal object QuinnBridge {
    external fun run(id: Long, url: String, address: String, roots: Array<ByteArray>, callback: QuinnSession): Int
    external fun write(id: Long, bytes: ByteArray): Boolean
    external fun writeState(fd: Int): Int
    external fun stop(id: Long)
}

@Keep
internal class QuinnSession(
    private val id: Long,
    private val host: String,
    private val pins: CertificatePinningPolicy,
    private var token: String?,
    @Volatile private var waiting: CancellableContinuation<FrameConnection>?,
    override val kind: TransportKind,
) : FrameConnection {
    private val closed = AtomicBoolean()
    private val frames = Channel<ByteArray>(128)
    private val decoder = LengthPrefixedReader(RelayProtocol.MAX_FRAME_SIZE)
    private lateinit var trust: X509TrustManager

    private val ws = kind == TransportKind.WEBSOCKET
    override val dedicatedQuic: Boolean get() = !ws
    @Volatile
    private var direct = false
    override val negotiatedProtocol: String
        get() = when {
            direct && !ws -> "aether-relay-rs/2"
            direct -> "aether-relay/1"
            ws -> "WEBSOCKET"
            else -> "h3"
        }
    override val incoming: ReceiveChannel<ByteArray> get() = frames
    override val isOpen: Boolean get() = !closed.get() && waiting == null

    fun run(url: URI) {
        if (!active()) return
        var result = -1
        try {
            NativeRelaySetup.result = null
            NativeRelaySetup.stage = "roots"
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
            val roots = trust.acceptedIssuers.map { it.encoded }.toTypedArray()
            val ip = checkNotNull(InetAddress.getByName(host).hostAddress)
            val port = url.port.takeIf { it > 0 } ?: NetworkConfig.DEFAULT_TLS_PORT
            val address = if (':' in ip) "[$ip]:$port" else "$ip:$port"
            NativeRelaySetup.stage = "native"
            if (active()) result = QuinnBridge.run(id, url.toASCIIString(), address, roots, this)
        } catch (_: Exception) {
            result = -1
        } finally {
            NativeRelaySetup.result = result
            token = null
            val error = when (result) {
                -2 -> PreferQuic()
                401 -> TransportUnauthorizedException("relay rejected the token")
                else -> TransportException("native relay closed ($result)")
            }
            closed.set(true)
            frames.close(error)
            waiting?.let { if (it.isActive) it.resumeWithException(error) }
            waiting = null
        }
    }

    fun active(): Boolean = !closed.get()

    /** Called only after rustls verifies TLS 1.3 and the URL hostname. Enforce Android trust and pins too. */
    fun authorize(chain: Array<ByteArray>): ByteArray {
        NativeRelaySetup.stage = "chain"
        val factory = CertificateFactory.getInstance("X.509")
        val certs = chain.map { factory.generateCertificate(ByteArrayInputStream(it)) as X509Certificate }.toTypedArray()
        val auth = when (certs.first().publicKey.algorithm) {
            "EC" -> "ECDHE_ECDSA"
            "RSA" -> "ECDHE_RSA"
            else -> return byteArrayOf()
        }
        val validated = X509TrustManagerExtensions(trust).checkServerTrusted(certs, auth, host)
        NativeRelaySetup.stage = "pins"
        pins.okHttpPinner().check(host, validated)
        NativeRelaySetup.stage = "authorized"
        val bearer = checkNotNull(token)
        token = null
        return if (active()) "Bearer $bearer".toByteArray() else byteArrayOf()
    }

    fun directReady(): Boolean {
        // The TLS and dedicated QUIC ALPNs share this callback. The
        // connector kind still determines framing and the protocol label.
        direct = true
        return ready()
    }

    fun ready(): Boolean {
        NativeRelaySetup.stage = "accepted"
        val cont = waiting ?: return false
        if (!active() || !cont.isActive) return false
        waiting = null
        cont.resume(this)
        return true
    }

    @Volatile
    private var lastSymbolMillis: Long? = null

    /** JNI callback for one new authenticated repair or data symbol. No frame or receipt yet. */
    fun symbol() {
        if (active() && direct && !ws) lastSymbolMillis = android.os.SystemClock.elapsedRealtime()
    }

    override fun receivingRecord(windowMillis: Long): Boolean {
        val last = lastSymbolMillis ?: return false
        return active() && android.os.SystemClock.elapsedRealtime() - last in 0L until windowMillis
    }

    fun receive(bytes: ByteArray): Boolean {
        if (!active()) return false
        if (ws) return bytes.size in 1..RelayProtocol.MAX_FRAME_SIZE && frames.trySend(bytes).isSuccess
        return decoder.feed(bytes).all { frames.trySend(it).isSuccess }
    }

    override suspend fun send(frame: ByteArray) {
        require(frame.isNotEmpty() && frame.size <= RelayProtocol.MAX_FRAME_SIZE)
        if (!isOpen || !QuinnBridge.write(id, if (ws) frame else WireFrameCodec.lengthPrefix(frame))) {
            close("send failed")
            throw TransportException("native relay send failed")
        }
    }

    override fun close(reason: String) {
        if (closed.compareAndSet(false, true)) {
            QuinnBridge.stop(id)
            frames.close()
        }
    }
}
