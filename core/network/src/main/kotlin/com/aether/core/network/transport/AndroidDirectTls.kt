package com.aether.core.network.transport

import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.aether.core.network.codec.WireFrameCodec
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/** The app's own TLS provider, DNS, socket factory, hostname verifier and pins. Direct routes only. */
@RequiresApi(29)
internal class AndroidDirectTls(
    private val client: OkHttpClient,
    private val origin: URI,
    private val probe: Boolean,
) {
    suspend fun connect(token: String): FrameConnection =
        withTimeoutOrNull(SETUP_MS) {
            suspendCancellableCoroutine<FrameConnection> { waiting ->
                val pipe = Pipe(client)
                waiting.invokeOnCancellation { pipe.close("cancelled") }
                pipe.scope.launch {
                    try {
                        pipe.open(client, origin, token, probe)
                        waiting.resume(pipe)
                    } catch (error: Exception) {
                        if (waiting.isActive) {
                            waiting.resumeWithException(
                                if (error is TransportException) error else TransportException("platform setup failed", error),
                            )
                        }
                        pipe.close("setup failed")
                    }
                }
            }
        } ?: throw TransportUnavailableException("platform setup timed out")

    /** An authenticated HTTP/1.1-only gateway may still use the existing WebSocket connector. */
    class Legacy : TransportException("dedicated relay ALPN unavailable")

    private class Pipe(client: OkHttpClient) : FrameConnection {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val raw = RelaySocketFactory(client.socketFactory, constrainedSetup = true).createSocket()
        private val closed = AtomicBoolean()
        private val input = Channel<ByteArray>(128)
        private val output = Channel<ByteArray>(8)
        override val kind = TransportKind.WEBSOCKET
        override val negotiatedProtocol = ALPN
        override val incoming: ReceiveChannel<ByteArray> get() = input
        override val isOpen: Boolean get() = !closed.get()

        fun open(client: OkHttpClient, origin: URI, token: String, probe: Boolean) {
            val host = origin.host.removeSurrounding("[", "]")
            val port = origin.port.takeIf { it > 0 } ?: 443
            val address = client.dns.lookup(host).firstOrNull() ?: throw TransportUnavailableException("no gateway address")
            val start = SystemClock.elapsedRealtime()
            raw.connect(InetSocketAddress(address, port), CONNECT_MS)
            if (probe && SystemClock.elapsedRealtime() - start < PROBE_MS) throw PreferQuic()
            raw.tcpNoDelay = true
            val tls = client.sslSocketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.soTimeout = SETUP_MS.toInt()
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.sslParameters = tls.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                applicationProtocols = arrayOf(ALPN, "http/1.1")
            }
            tls.startHandshake()
            val session = tls.session
            if (!client.hostnameVerifier.verify(host, session)) throw SSLPeerUnverifiedException("gateway identity")
            client.certificatePinner.check(host, session.peerCertificates.toList())
            when (tls.applicationProtocol) {
                ALPN -> Unit
                "http/1.1", "", null -> throw Legacy()
                else -> throw TransportException("unexpected relay protocol")
            }
            val reader = DataInputStream(tls.inputStream)
            val writer = DataOutputStream(tls.outputStream)
            authorizeRelay(reader, writer, token)
            tls.soTimeout = 0
            scope.launch {
                runIo {
                    for (bytes in output) {
                        writer.write(bytes)
                        writer.flush()
                    }
                }
            }
            scope.launch {
                runIo {
                    while (isOpen) input.send(readRelayFrame(reader))
                }
            }
        }

        private suspend fun runIo(block: suspend () -> Unit) {
            try {
                block()
            } catch (_: ClosedSendChannelException) {
                // Session shutdown raced a pending frame.
            } catch (error: IOException) {
                input.close(TransportException("direct relay stopped", error))
            } finally {
                close("finished")
            }
        }

        override suspend fun send(frame: ByteArray) {
            require(frame.size in 1..RelayProtocol.MAX_FRAME_SIZE)
            val bytes = WireFrameCodec.lengthPrefix(frame)
            if (!isOpen || !output.trySend(bytes).isSuccess) {
                close("writer unavailable")
                throw TransportException("direct relay unavailable")
            }
        }

        override fun close(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            output.close()
            input.close()
            scope.cancel()
            runCatching { raw.close() }
        }
    }

    private companion object {
        const val ALPN = "aether-relay/1"
        const val SETUP_MS = 480_000L
        const val CONNECT_MS = 90_000
        const val PROBE_MS = 900L
    }
}

internal fun authorizeRelay(reader: DataInputStream, writer: DataOutputStream, token: String) {
    require(token.isNotEmpty() && token.all { it.code in 33..126 })
    val auth = "Bearer $token".toByteArray()
    require(auth.size <= 4096)
    val preface = ByteArray(auth.size + 2)
    preface[0] = (auth.size ushr 8).toByte()
    preface[1] = auth.size.toByte()
    auth.copyInto(preface, 2)
    writer.write(preface)
    writer.flush()
    when (reader.readUnsignedShort()) {
        200 -> Unit
        401 -> throw TransportUnauthorizedException("relay rejected the token")
        else -> throw TransportException("relay refused connection")
    }
}

internal fun readRelayFrame(reader: DataInputStream): ByteArray {
    val size = reader.readInt()
    if (size !in 1..RelayProtocol.MAX_FRAME_SIZE) throw IOException("relay frame length")
    return ByteArray(size).also { reader.readFully(it) }
}
