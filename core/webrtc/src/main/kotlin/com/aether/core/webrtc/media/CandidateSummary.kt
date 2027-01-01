package com.aether.core.webrtc.media

/**
 * What a log may say about an ICE candidate: its type and transport, never its address. [sdp] is the candidate line,
 * `candidate:<foundation> <component> <transport> <priority> <address> <port> typ <type> …`.
 */
internal fun candidateSummary(sdp: String): String {
    val fields = sdp.split(' ')
    val transport = fields.getOrNull(TRANSPORT_FIELD)?.lowercase()?.takeIf { it in TRANSPORTS } ?: "?"
    val type = fields.getOrNull(fields.indexOf("typ") + 1)?.takeIf { it in CANDIDATE_TYPES } ?: "?"
    return "$type/$transport"
}

private const val TRANSPORT_FIELD = 2
private val TRANSPORTS = setOf("udp", "tcp", "ssltcp", "tls")
private val CANDIDATE_TYPES = setOf("host", "srflx", "prflx", "relay")
