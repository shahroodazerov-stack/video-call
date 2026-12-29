package com.aether.core.network.transport

import android.os.Build
import com.aether.core.network.BuildConfig
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.NetworkConfig
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Optional dedicated TLS client for direct constrained routes. Honor the configured proxy. */
internal class SlowWebSocket(
    private val client: OkHttpClient,
    config: NetworkConfig,
    pins: CertificatePinningPolicy,
    enabled: Boolean,
    scarce: () -> Boolean,
    private val reuseProbe: Boolean = false,
) : FrameConnector {
    override val kind = TransportKind.WEBSOCKET
    private val origin = URI(config.apiBaseUrl)
    private val platform = OkHttpWebSocketConnector(client, config.apiBaseUrl, scarce = scarce)
    private val native = if (enabled) QuinnConnector(config, pins, kind, reuseProbe) else null

    override suspend fun connect(bearerToken: String): FrameConnection {
        val direct = native ?: return platform.connect(bearerToken)
        val proxy = withContext(Dispatchers.IO) {
            val routes = client.proxy?.let { listOf(it) } ?: client.proxySelector.select(origin)
            routes.any { it.type() != Proxy.Type.DIRECT }
        }
        if (proxy) return platform.connect(bearerToken)
        if (Build.VERSION.SDK_INT >= 29 && BuildConfig.ADAPTIVE_TLS) {
            return try {
                AndroidDirectTls(client, origin, reuseProbe).connect(bearerToken)
            } catch (_: AndroidDirectTls.Legacy) {
                platform.connect(bearerToken)
            }
        }
        return direct.connect(bearerToken)
    }
}
