package com.aether.core.network.http

import com.aether.core.network.server.PinnedServerTls

/**
 * Deployment configuration of the networking stack, provided by `:app` (debug/release flavours point at
 * different gateways).
 *
 * @property apiBaseUrl `https://host[:port]` of the gateway (REST, relay, media). Always TLS (TLS 1.3 on the server).
 * @property quicHosts hosts known to speak HTTP/3 on [quicPort]; Cronet races QUIC for them from the first request
 *   instead of waiting for an `Alt-Svc` header (the gateway advertises one too).
 * @property pins certificate pins; see [PinSet] for the rotation rules.
 * @property linkPreviewProxyUrl optional privacy proxy base URL for link previews (Phase 076); defaults to the gateway.
 */
data class NetworkConfig(
    val apiBaseUrl: String,
    val quicHosts: List<String> = emptyList(),
    val quicPort: Int = DEFAULT_TLS_PORT,
    val pins: List<PinSet> = emptyList(),
    val userAgent: String = "Aether-Android",
    val linkPreviewProxyUrl: String? = null,
    /** Explicit deployment opt-in. The platform can negotiate HTTP/2 even with a QUIC hint. */
    val platformRelay: Boolean = false,
    /** Pre-seeded signed `aether-bridge://v1/...` URIs for censorship-resistant Stealth Mode. */
    val stealthBridges: List<String> = emptyList(),
    /** Whether Stealth Mode starts enabled before user preferences override it. */
    val stealthEnabledByDefault: Boolean = false,
    /** A self-hosted gateway trusted by its own key instead of a certificate authority; [apiBaseUrl] is then its. */
    val pinnedServer: PinnedServerTls? = null,
    /** Nothing leaves the phone except through Tor. */
    val maxPrivacy: Boolean = false,
) {
    init {
        require(apiBaseUrl.startsWith("https://")) { "the gateway is only reachable over TLS" }
    }

    /** Host part of [apiBaseUrl]. */
    val apiHost: String get() = apiBaseUrl.removePrefix("https://").substringBefore('/').substringBefore(':')

    fun url(path: String): String = apiBaseUrl.trimEnd('/') + "/" + path.trimStart('/')

    companion object {
        const val DEFAULT_TLS_PORT = 443
    }
}
