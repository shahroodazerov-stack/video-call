package com.aether.core.webrtc.telecom

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Display data of a call handed to Telecom (shown on car head units, watches, lock screen). */
data class TelecomCallInfo(
    val callId: String,
    val peerId: String,
    val displayName: String,
    val video: Boolean,
    val incoming: Boolean,
)

/** Process-wide mapping between Aether call ids and live [AetherConnection]s. */
@Singleton
class TelecomCallRegistry @Inject constructor() {
    @Volatile
    var events: TelecomCallEvents? = null

    private val infos = ConcurrentHashMap<String, TelecomCallInfo>()
    private val connections = ConcurrentHashMap<String, AetherConnection>()

    /** Routes chosen before Telecom created the connection. */
    private val routes = ConcurrentHashMap<String, TelecomAudioEndpoint>()

    fun prepare(info: TelecomCallInfo) {
        infos[info.callId] = info
    }

    fun info(callId: String): TelecomCallInfo? = infos[callId]

    internal fun attach(callId: String, connection: AetherConnection) {
        connections[callId] = connection
        routes.remove(callId)?.let(connection::requestRoute)
    }

    /** Moves the call's audio in Telecom, which may still be creating the connection. */
    fun requestRoute(callId: String, route: TelecomAudioEndpoint) {
        if (infos.containsKey(callId)) routes[callId] = route
        connections[callId]?.let { connection -> routes.remove(callId)?.let(connection::requestRoute) }
    }

    fun connection(callId: String): AetherConnection? = connections[callId]

    internal fun remove(callId: String) {
        connections.remove(callId)
        infos.remove(callId)
        routes.remove(callId)
    }

    val activeCallIds: Set<String> get() = connections.keys.toSet()
}
