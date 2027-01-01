package com.aether.core.network.server

import com.aether.core.common.log.SafeLogger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A TURN server on this phone's loopback address for WebRTC to use, which carries every connection to the gateway
 * inside the app's own pinned TLS: the access key goes with it, the TLS hello is the one the rest of the app sends,
 * and nothing that says "call" crosses the network.
 *
 * @param client the pinned client, whose socket factory, certificate check and address resolution are reused.
 */
class LocalRelayTunnel(
    private val code: ServerCode,
    private val client: OkHttpClient,
    private val onNewAddresses: (ServerCode) -> Unit = {},
) {
    /** Replaced when the gateway, asked over Tor, says it has moved. */
    @Volatile
    private var directHosts = code.directHosts

    /** Bound on first use; accepting runs for as long as the process does. */
    private val listener: ServerSocket by lazy {
        ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK)).also { server ->
            thread(name = "relay-tunnel", isDaemon = true) {
                while (!server.isClosed) {
                    val local = try {
                        server.accept()
                    } catch (e: IOException) {
                        SafeLogger.w(TAG) { "tunnel stopped accepting: ${e.javaClass.simpleName}" }
                        break
                    }
                    thread(name = "relay-tunnel-up", isDaemon = true) { carry(local) }
                }
            }
        }
    }

    /** What WebRTC is given as its only ICE server. */
    val url: String get() = "turn:$LOOPBACK:${listener.localPort}?transport=tcp"

    private fun carry(local: Socket) {
        try {
            local.use {
                local.tcpNoDelay = true
                connect().use { remote ->
                    // Taken here: a socket that the other direction has already closed refuses to hand out a stream, and
                    // that failure must not be thrown on a thread where nothing catches it.
                    val fromPhone = local.inputStream
                    val toPhone = local.outputStream
                    val fromGateway = remote.inputStream
                    val toGateway = remote.outputStream
                    val down = thread(name = "relay-tunnel-down", isDaemon = true) {
                        pipe(fromGateway, toPhone)
                        local.close()
                    }
                    pipe(fromPhone, toGateway)
                    remote.close()
                    down.join()
                }
            }
        } catch (e: IOException) {
            SafeLogger.w(TAG) { "tunnel closed: ${e.javaClass.simpleName}" }
        }
    }

    private fun pipe(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(BUFFER)
        try {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                to.write(buffer, 0, n)
                to.flush()
            }
        } catch (_: IOException) {
            // Either side hanging up ends the tunnel.
        }
    }

    /** A connection to the first of the gateway's addresses that answers, upgraded to the relay. */
    private fun connect(): Socket = try {
        dial()
    } catch (e: IOException) {
        // A home connection's address changes. With a Tor address the gateway can still be asked where it is now.
        if (code.onionHost == null || !learnAddresses()) throw e
        dial()
    }

    private fun learnAddresses(): Boolean = try {
        val request = Request.Builder().url("https://${PinnedServerTls.HOST}:${code.port}/v1/gateway/code").build()
        val told = client.newCall(request).execute().use { if (it.isSuccessful) ServerCode.parse(it.body.string()) else null }
        // Only the addresses may change: the certificate key, the access key and both ports of entry stay.
        val same = told != null && told.copy(hosts = code.hosts) == code && told.onionHost == code.onionHost
        if (same && told.directHosts.isNotEmpty() && told.directHosts != directHosts) {
            directHosts = told.directHosts
            onNewAddresses(told)
            true
        } else {
            false
        }
    } catch (e: IOException) {
        SafeLogger.w(TAG) { "could not ask for the gateway's address: ${e.javaClass.simpleName}" }
        false
    }

    private fun dial(): Socket {
        var failure: IOException = IOException("the gateway has no address")
        for (address in addresses()) {
            val tcp = Socket()
            try {
                tcp.connect(InetSocketAddress(address, code.port), client.connectTimeoutMillis)
                tcp.tcpNoDelay = true
                tcp.soTimeout = client.readTimeoutMillis
                val tls = client.sslSocketFactory.createSocket(tcp, PinnedServerTls.HOST, code.port, true) as SSLSocket
                tls.startHandshake()
                if (!client.hostnameVerifier.verify(PinnedServerTls.HOST, tls.session)) throw IOException("not the gateway")
                upgrade(tls)
                tls.soTimeout = 0
                return tls
            } catch (e: IOException) {
                tcp.close()
                failure = e
            }
        }
        throw failure
    }

    /**
     * Calls stay direct when texts go through Tor. The client's resolver then answers with a stand-in, so the
     * code's own addresses are looked up here; the onion name is not one of them.
     */
    private fun addresses(): List<InetAddress> {
        if (code.onionHost == null) return client.dns.lookup(PinnedServerTls.HOST)
        return directHosts.flatMap { host -> runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList()) }
    }

    private fun upgrade(tls: SSLSocket) {
        val cookie = code.key?.let { "Cookie: sid=$it\r\n" }.orEmpty()
        val request = "GET /v1/relay/turn HTTP/1.1\r\nHost: ${code.hosts.first()}\r\n$cookie" +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
        tls.outputStream.write(request.toByteArray(Charsets.US_ASCII))
        tls.outputStream.flush()
        // Byte by byte: whatever follows the blank line already belongs to TURN.
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = tls.inputStream.read()
            if (next < 0 || head.length > MAX_HEAD) throw IOException("no answer to the upgrade")
            head.append(next.toChar())
        }
        if (!head.startsWith("HTTP/1.1 101")) throw IOException("the gateway refused the upgrade")
    }

    private companion object {
        const val TAG = "RelayTunnel"
        const val LOOPBACK = "127.0.0.1"
        const val BACKLOG = 8
        const val BUFFER = 4096
        const val MAX_HEAD = 4096
    }
}
