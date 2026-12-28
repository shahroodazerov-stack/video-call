package com.aether.core.network.transport

import java.net.URI
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/** Sample only requests the application has already started. No extra connection or HTTP request. */
internal class GatewayStartup(
    private val running: () -> List<Any>,
) {
    suspend fun stalled(): Boolean {
        delay(STARTUP_GRACE_MS)
        val active = running()
        if (active.isEmpty()) return false
        delay(OBSERVE_MS)
        val later = running()
        return active.any { initial -> later.any { it === initial } }
    }

    companion object {
        private const val STARTUP_GRACE_MS = 500L
        private const val OBSERVE_MS = 2_500L

        fun forOrigin(client: OkHttpClient, origin: String): GatewayStartup {
            val base = URI(origin)
            val port = if (base.port < 0) DEFAULT_PORT else base.port
            return GatewayStartup {
                client.dispatcher.runningCalls().filter { call ->
                    val url = call.request().url
                    url.host.equals(base.host, ignoreCase = true) && url.port == port && url.scheme == base.scheme
                }
            }
        }

        private const val DEFAULT_PORT = 443
    }
}
