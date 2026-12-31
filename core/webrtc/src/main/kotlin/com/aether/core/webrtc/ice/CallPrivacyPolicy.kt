package com.aether.core.webrtc.ice

/**
 * Privacy policy for call connectivity, bound in `:app` to the "Protect IP address in calls" preference. When
 * [relayOnly] is true, ICE gathers relay candidates only (`iceTransportPolicy = relay`), so peers and SFUs only ever
 * see the TURN server's address, never the device's. Read once per connection attempt.
 */
fun interface CallPrivacyPolicy {
    suspend fun relayOnly(): Boolean

    /**
     * TURN-over-TLS addresses of a self-hosted gateway, which relays calls on the port it serves everything else on.
     * When there are any, they are the only ICE servers: no STUN, no UDP, nothing that looks like a call.
     */
    fun ownRelayUrls(): List<String> = emptyList()

    companion object {
        val DIRECT_ALLOWED = CallPrivacyPolicy { false }
    }
}
