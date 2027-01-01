package com.aether.core.webrtc.ice

import okhttp3.OkHttpClient

/** A self-hosted gateway's connection for one room, see [CallPrivacyPolicy.ownRoom]. */
class OwnRoom(val http: OkHttpClient, val relay: List<IceServerSpec>)

/**
 * Privacy policy for call connectivity, bound in `:app` to the "Protect IP address in calls" preference. When
 * [relayOnly] is true, ICE gathers relay candidates only (`iceTransportPolicy = relay`), so peers and SFUs only ever
 * see the TURN server's address, never the device's. Read once per connection attempt.
 */
fun interface CallPrivacyPolicy {
    suspend fun relayOnly(): Boolean

    /**
     * TURN addresses of a self-hosted gateway's relay, reached through the app's own connection to it. When there
     * are any, they are the only ICE servers: no STUN, no UDP, nothing on the network that looks like a call.
     */
    fun ownRelayUrls(): List<String> = emptyList()

    /** `false` while nothing may connect directly: no call of any kind is then placed, taken or joined. */
    val callsAllowed: Boolean get() = true

    /**
     * How a room of that gateway is reached, `null` for the hosted service: the client that accepts its certificate,
     * for the room's signalling, and its relay for the media. [callId] is what the credentials are asked for.
     */
    suspend fun ownRoom(callId: ByteArray): OwnRoom? = null

    companion object {
        val DIRECT_ALLOWED = CallPrivacyPolicy { false }
    }
}
