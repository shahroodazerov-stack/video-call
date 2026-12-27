package com.aether.core.sync.history

import com.aether.core.common.log.SafeLogger
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.TrafficCategory
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Gateway relay for history chunks (`/v1/history/{transfer}/{index}`), readable only by the same account. */
interface HistoryRelay {
    suspend fun put(transferId: ByteArray, index: Int, data: ByteArray)

    suspend fun get(transferId: ByteArray, index: Int): ByteArray?

    suspend fun delete(transferId: ByteArray)
}

class HttpHistoryRelay(private val http: AuthenticatedHttp) : HistoryRelay {
    override suspend fun put(transferId: ByteArray, index: Int, data: ByteArray) {
        http.execute(
            HttpRequest("PUT", url(transferId, index), body = data, contentType = OCTETS, category = TrafficCategory.SYNC),
        )
    }

    override suspend fun get(transferId: ByteArray, index: Int): ByteArray? =
        http.executeOrNull(
            HttpRequest("GET", url(transferId, index), category = TrafficCategory.SYNC, maxResponseBytes = MAX_CHUNK + 1),
        )?.body

    override suspend fun delete(transferId: ByteArray) {
        http.execute(HttpRequest("DELETE", http.url(base(transferId)), category = TrafficCategory.SYNC))
    }

    private fun base(transferId: ByteArray) = "v1/history/" + Base64.getUrlEncoder().withoutPadding().encodeToString(transferId)

    private fun url(transferId: ByteArray, index: Int) =
        http.url(base(transferId) + "/" + if (index == HistoryCodec.MANIFEST) "manifest" else index.toString())

    private companion object {
        const val OCTETS = "application/octet-stream"
        const val MAX_CHUNK = 1 shl 20
    }
}

/**
 * Same-network transfer: the primary serves sealed chunks over plain TCP on the LAN (they are already end-to-end
 * encrypted and bound to the transfer). Request: 16-byte transfer id + chunk index; reply: length + bytes, or -1.
 */
internal class LanHistoryServer(private val transferId: ByteArray, private val chunks: List<ByteArray>) : AutoCloseable {
    private val socket = ServerSocket(0)
    private val sent = BooleanArray(chunks.size)
    private val closed = AtomicBoolean(false)

    @Volatile
    var connected = false
        private set

    val port: Int get() = socket.localPort
    val complete: Boolean get() = synchronized(sent) { sent.all { it } }

    /** How many different chunks have gone out. */
    val served: Int get() = synchronized(sent) { sent.count { it } }

    fun start() {
        thread(name = "history-lan", isDaemon = true) {
            while (!closed.get()) {
                val client = try {
                    socket.accept()
                } catch (e: SocketException) {
                    if (!closed.get()) SafeLogger.w(TAG, e) { "LAN history server stopped" }
                    break
                }
                thread(name = "history-lan-client", isDaemon = true) { serve(client) }
            }
        }
    }

    private fun serve(client: Socket) = client.use {
        it.soTimeout = READ_TIMEOUT_MS
        val input = DataInputStream(it.getInputStream().buffered())
        val output = DataOutputStream(it.getOutputStream().buffered())
        try {
            while (true) {
                val id = ByteArray(transferId.size).also(input::readFully)
                val index = input.readInt()
                // Only the companion knows the transfer id; anything else on the network does not count.
                val ours = id.contentEquals(transferId)
                if (ours) connected = true
                val chunk = chunks.getOrNull(index)?.takeIf { ours }
                if (chunk == null) {
                    output.writeInt(-1)
                } else {
                    output.writeInt(chunk.size)
                    output.write(chunk)
                    synchronized(sent) { sent[index] = true }
                }
                output.flush()
            }
        } catch (e: EOFException) {
            SafeLogger.d(TAG) { "LAN client finished (${e.javaClass.simpleName})" }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "LAN client dropped" }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) socket.close()
    }

    companion object {
        private const val TAG = "HistoryLan"
        private const val READ_TIMEOUT_MS = 30_000

        /** Site-local IPv4 addresses this device can be reached at on the current network. */
        fun localEndpoints(port: Int): List<String> = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .map { "${it.hostAddress}:$port" }
        } catch (e: SocketException) {
            SafeLogger.w(TAG, e) { "no network interfaces" }
            emptyList()
        }
    }
}

/** Companion side of [LanHistoryServer]. */
internal class LanHistoryClient private constructor(private val socket: Socket, private val transferId: ByteArray) : AutoCloseable {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())

    /** Null when the primary can no longer be reached this way. */
    fun fetchOrNull(index: Int): ByteArray? = try {
        fetch(index)
    } catch (e: IOException) {
        SafeLogger.w("HistoryLan", e) { "LAN transfer dropped; using the relay" }
        null
    }

    private fun fetch(index: Int): ByteArray? {
        output.write(transferId)
        output.writeInt(index)
        output.flush()
        val size = input.readInt()
        if (size < 0) return null
        if (size > MAX_CHUNK) throw IOException("LAN chunk too large")
        return ByteArray(size).also(input::readFully)
    }

    override fun close() = socket.close()

    companion object {
        private const val MAX_CHUNK = 1 shl 20

        /** Connects to the first reachable endpoint, or returns null (not on the same network). */
        fun connect(endpoints: List<String>, transferId: ByteArray, timeoutMs: Int): LanHistoryClient? {
            endpoints.forEach { endpoint ->
                val host = endpoint.substringBeforeLast(':')
                val port = endpoint.substringAfterLast(':').toIntOrNull() ?: return@forEach
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    socket.soTimeout = timeoutMs * READ_FACTOR
                    return LanHistoryClient(socket, transferId)
                } catch (e: IOException) {
                    SafeLogger.d("HistoryLan") { "endpoint unreachable: ${e.javaClass.simpleName}" }
                    socket.close()
                }
            }
            return null
        }

        private const val READ_FACTOR = 10
    }
}
