package com.aether.core.webrtc.ice

import java.net.URI

/** Native-free ICE server description (one `RTCIceServer`). */
data class IceServerSpec(
    val urls: List<String>,
    val username: String? = null,
    val password: String? = null,
    /** A self-signed gateway: WebRTC cannot be told its key, and the media inside is end-to-end encrypted anyway. */
    val unverifiedTls: Boolean = false,
) {
    override fun toString(): String = "IceServerSpec(urls=$urls, credentials=${if (username == null) "none" else "[REDACTED]"})"
}

/**
 * Ephemeral Coturn REST credentials as issued by the gateway's broker (`TurnCredentials`): username is
 * `"<expiry-unix-seconds>:<userId>"`, password is `base64(HMAC-SHA1(secret, username))`.
 */
data class TurnCredentialSet(val username: String, val password: String, val ttlSeconds: Int, val uris: List<String>) {
    /** Expiry parsed from the username, `null` if the broker used an opaque username. */
    val expiresAtEpochSeconds: Long? get() = username.substringBefore(':').toLongOrNull()

    override fun toString(): String = "TurnCredentialSet(uris=$uris, ttl=$ttlSeconds, secret=[REDACTED])"
}

/**
 * Turns broker credentials into the ICE server list (Phase 145): STUN, TURN over UDP and TCP on 3478, and TURN-TLS
 * on 443 (traverses firewalls that only allow HTTPS). URIs missing from the broker's list are derived from its host so
 * every transport is always offered; order is UDP → TCP → TLS, i.e. cheapest first.
 */
object IceServerPlanner {
    const val TURN_PORT = 3478
    const val TURNS_PORT = 443

    fun plan(credentials: TurnCredentialSet?, fallbackStun: List<String> = emptyList()): List<IceServerSpec> {
        if (credentials == null) return if (fallbackStun.isEmpty()) emptyList() else listOf(IceServerSpec(fallbackStun))
        val hosts = credentials.uris.mapNotNull(::hostOf).distinct()
        val stun = (credentials.uris.filter { it.startsWith("stun:") } + hosts.map { "stun:$it:$TURN_PORT" } + fallbackStun).distinct()
        val given = credentials.uris.filter { it.startsWith("turn:") || it.startsWith("turns:") }
        val derived = hosts.flatMap { host ->
            listOf(
                "turn:$host:$TURN_PORT?transport=udp",
                "turn:$host:$TURN_PORT?transport=tcp",
                "turns:$host:$TURNS_PORT?transport=tcp",
            )
        }
        val turn = (given + derived).distinctBy(::canonical).sortedBy(::transportRank)
        return buildList {
            if (stun.isNotEmpty()) add(IceServerSpec(stun))
            if (turn.isNotEmpty()) add(IceServerSpec(turn, credentials.username, credentials.password))
        }
    }

    /** The ICE servers of a self-hosted gateway: its own relay addresses, or nothing without credentials. */
    fun ownRelay(urls: List<String>, credentials: TurnCredentialSet?): List<IceServerSpec> {
        if (credentials == null) return emptyList()
        return listOf(IceServerSpec(urls, credentials.username, credentials.password, unverifiedTls = true))
    }

    /** Extracts the host of `stun:`/`turn:`/`turns:` URIs (RFC 7064/7065), IPv6 literals included. */
    fun hostOf(uri: String): String? {
        val scheme = uri.substringBefore(':', "")
        if (scheme !in setOf("stun", "stuns", "turn", "turns")) return null
        val rest = uri.substringAfter(':').substringBefore('?')
        if (rest.startsWith("[")) return rest.substringBefore(']') + "]"
        return rest.substringBefore(':').takeIf { it.isNotBlank() }
    }

    private fun canonical(uri: String): String {
        val scheme = uri.substringBefore(':')
        val host = hostOf(uri) ?: return uri
        val portPart = uri.substringAfter(':').substringBefore('?').removePrefix(host).removePrefix(":")
        val port = portPart.toIntOrNull() ?: if (scheme == "turns") TURNS_PORT else TURN_PORT
        val transport = uri.substringAfter("transport=", if (scheme == "turns") "tcp" else "udp").lowercase()
        return "$scheme:$host:$port:$transport"
    }

    private fun transportRank(uri: String): Int = when {
        uri.startsWith("turns:") -> 2
        uri.contains("transport=tcp") -> 1
        else -> 0
    }

    /** Validates that a URI is syntactically usable (used for defensive filtering of broker data). */
    fun isValid(uri: String): Boolean = hostOf(uri) != null && runCatching { URI(uri) }.isSuccess
}
