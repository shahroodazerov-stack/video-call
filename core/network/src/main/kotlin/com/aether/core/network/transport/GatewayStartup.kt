package com.aether.core.network.transport

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Native relay only. Prefer passive evidence, then bound the first flight on an unknown path. */
internal class GatewayStartup(
    private val running: () -> List<Any>,
    private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val delayedConnect: suspend () -> Boolean = { false },
) {
    private data class Observation(val network: Long, val time: Long, val slow: Boolean)

    @Volatile
    private var last: Observation? = null

    suspend fun stalled(network: Long): Boolean {
        last?.let { if (it.network == network && nowMillis() - it.time in 0 until FRESH_MS) return it.slow }
        delay(STARTUP_GRACE_MS)
        val active = running()
        val slow = if (active.isEmpty()) {
            delayedConnect()
        } else {
            delay(OBSERVE_MS)
            val later = running()
            active.any { initial -> later.any { it === initial } }
        }
        last = Observation(network, nowMillis(), slow)
        return slow
    }

    companion object {
        private const val STARTUP_GRACE_MS = 500L
        private const val OBSERVE_MS = 2_500L
        private const val DEFAULT_PORT = 443
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val FRESH_MS = 120_000L
        private const val TCP_WAIT_MS = 900

        fun forOrigin(client: OkHttpClient, origin: String, passiveOnly: Boolean = false): GatewayStartup {
            val base = URI(origin)
            val port = if (base.port < 0) DEFAULT_PORT else base.port
            return GatewayStartup(
                running = {
                    client.dispatcher.runningCalls().filter { call ->
                        val url = call.request().url
                        url.host.equals(base.host, ignoreCase = true) && url.port == port && url.scheme == base.scheme
                    }
                },
                delayedConnect = { !passiveOnly && withContext(Dispatchers.IO) { slowPath(client, base, port) } },
            )
        }

        // Only contact the configured TLS gateway, through its ordinary socket factory.
        // Carry no application bytes or token. A timeout is not an authentication result.
        private fun slowPath(client: OkHttpClient, base: URI, port: Int): Boolean {
            if (base.scheme != "https") return false
            val proxies = client.proxy?.let { listOf(it) } ?: client.proxySelector.select(base)
            if (proxies.any { it.type() != Proxy.Type.DIRECT }) return true
            return try {
                val ip = client.dns.lookup(base.host).firstOrNull() ?: return false
                client.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), TCP_WAIT_MS)
                }
                false
            } catch (_: SocketTimeoutException) {
                true
            } catch (_: IOException) {
                // A refused TCP port does not establish that the UDP service is slow.
                false
            }
        }
    }
}
