package com.aether.core.network.stealth

import java.net.InetAddress
import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Transport camouflage mode for a stealth edge bridge. */
@Serializable
enum class BridgeMode {
    @SerialName("reality")
    REALITY,

    @SerialName("cdn_ws")
    CDN_WS,
}

/**
 * Signed `aether-bridge://v1/<base64url>` descriptor matching `aether_stealth::descriptor::BridgeDescriptor`.
 *
 * A descriptor specifies only a replaceable edge bridge or CDN front (never the hidden origin gateway).
 */
@Serializable
data class BridgeDescriptor(
    val id: String,
    val mode: BridgeMode,
    @SerialName("endpoint_host") val endpointHost: String,
    val port: Int = DEFAULT_PORT,
    @SerialName("cover_sni") val coverSni: String,
    @SerialName("host_header") val hostHeader: String? = null,
    @SerialName("cover_path") val coverPath: String? = null,
    @SerialName("bridge_pubkey") val bridgePubkey: String,
    @SerialName("short_id") val shortId: String,
    @SerialName("spki_pin") val spkiPin: String? = null,
    val weight: Int = DEFAULT_WEIGHT,
    @SerialName("expires_at_s") val expiresAtSeconds: Long = 0L,
    val signature: String? = null,
) {
    /** True when [endpointHost] is a literal IPv4/IPv6 address and needs zero DNS lookups. */
    val isPinnedIp: Boolean
        get() = IPV4_REGEX.matches(endpointHost) || endpointHost.contains(':')

    fun pubkeyBytes(): ByteArray {
        val raw = Base64.getUrlDecoder().decode(bridgePubkey)
        require(raw.size == KEY_BYTES) { "bridge_pubkey must be 32 bytes" }
        return raw
    }

    fun shortIdBytes(): ByteArray {
        require(shortId.length == SHORT_ID_HEX_LEN) { "short_id must be 8 hex chars" }
        return ByteArray(SHORT_ID_BYTES) { i ->
            shortId.substring(i * 2, i * 2 + 2).toInt(HEX_RADIX).toByte()
        }
    }

    fun validate(nowSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND) {
        require(id.isNotBlank() && id.length <= MAX_ID_LEN) { "invalid bridge id" }
        require(endpointHost.isNotBlank() && endpointHost.length <= MAX_HOST_LEN && '/' !in endpointHost) {
            "invalid bridge endpoint_host"
        }
        require(port in 1..MAX_PORT) { "invalid bridge port" }
        require(coverSni.isNotBlank() && coverSni.length <= MAX_HOST_LEN && '/' !in coverSni) {
            "invalid cover_sni"
        }
        require(expiresAtSeconds == 0L || nowSeconds <= expiresAtSeconds) { "bridge descriptor expired" }
        pubkeyBytes()
        shortIdBytes()
        coverPath?.let { path ->
            require(path.startsWith('/') && '\r' !in path && '\n' !in path) { "invalid cover_path" }
        }
    }

    /** Canonical bytes signed by the operator's Ed25519 key (all fields except [signature]). */
    fun signingBytes(): ByteArray {
        val canonical = json.encodeToString(serializer(), copy(signature = null))
        return SIGN_DOMAIN + canonical.encodeToByteArray()
    }

    /** Verifies [signature] using [verifyEd25519] (injected from `:core:crypto` or JVM Ed25519). */
    fun verifySignature(
        operatorPublicKey: ByteArray,
        verifyEd25519: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
    ): Boolean {
        val sigText = signature ?: return false
        val sigBytes = runCatching { Base64.getUrlDecoder().decode(sigText) }.getOrNull() ?: return false
        if (sigBytes.size != SIGNATURE_BYTES || operatorPublicKey.size != KEY_BYTES) return false
        return verifyEd25519(operatorPublicKey, signingBytes(), sigBytes)
    }

    fun toUri(): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.encodeToString(serializer(), this).encodeToByteArray())
        return URI_PREFIX + encoded
    }

    /** Formats a pinned IP literal for socket connect without DNS resolution, or null if hostname. */
    fun pinnedInetAddressOrNull(): InetAddress? =
        if (isPinnedIp) runCatching { InetAddress.getByName(endpointHost) }.getOrNull() else null

    companion object {
        const val URI_PREFIX = "aether-bridge://v1/"
        const val DEFAULT_PORT = 443
        const val DEFAULT_WEIGHT = 100
        const val DEFAULT_COVER_PATH = "/api/v2/events"
        private const val KEY_BYTES = 32
        private const val SIGNATURE_BYTES = 64
        private const val SHORT_ID_BYTES = 4
        private const val SHORT_ID_HEX_LEN = 8
        private const val HEX_RADIX = 16
        private const val MAX_ID_LEN = 64
        private const val MAX_HOST_LEN = 253
        private const val MAX_PORT = 65_535
        private const val MAX_URI_LEN = 8_192
        private const val MILLIS_PER_SECOND = 1_000L
        private val SIGN_DOMAIN = "aether-bridge-descriptor-v1\u0000".encodeToByteArray()
        private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        fun parseUri(uri: String, nowSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND): BridgeDescriptor {
            val trimmed = uri.trim()
            require(trimmed.startsWith(URI_PREFIX)) { "expected $URI_PREFIX prefix" }
            val encoded = trimmed.removePrefix(URI_PREFIX)
            require(encoded.length <= MAX_URI_LEN) { "bridge URI too large" }
            val raw = Base64.getUrlDecoder().decode(encoded)
            val descriptor = json.decodeFromString(serializer(), raw.decodeToString())
            descriptor.validate(nowSeconds)
            return descriptor
        }
    }
}
