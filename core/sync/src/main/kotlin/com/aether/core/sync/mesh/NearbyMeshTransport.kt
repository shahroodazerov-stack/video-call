package com.aether.core.sync.mesh

import android.content.Context
import com.aether.core.common.log.SafeLogger
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.tasks.await

/**
 * Nearby Connections (`play-services-nearby`) mesh: advertises and discovers simultaneously with
 * `P2P_CLUSTER` (Bluetooth / BLE / Wi-Fi hotspot, no internet), requires matching comparison codes and carries `BYTES`
 * payloads. The advertised endpoint name is a random per-start token, so nothing identifying is broadcast; who
 * a peer is only becomes known through the hello inside the connection ([MeshMessenger]).
 *
 * Runtime permissions are the UI's job: `BLUETOOTH_SCAN`/`ADVERTISE`/`CONNECT` + `NEARBY_WIFI_DEVICES` on
 * API 33+, `ACCESS_FINE_LOCATION` below (declared in this module's manifest).
 */
class NearbyMeshTransport(context: Context) : MeshTransport {
    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val connected = ConcurrentHashMap.newKeySet<String>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val _events = MutableSharedFlow<MeshEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.SUSPEND)
    private val random = SecureRandom()
    private var localName = ""

    @Volatile
    private var listening = false

    override val events: SharedFlow<MeshEvent> = _events.asSharedFlow()

    private val requests = MutableStateFlow<Map<String, String>>(emptyMap())
    val pairingRequests = requests.asStateFlow()
    private val approved = ConcurrentHashMap.newKeySet<String>()

    /** Only call after the user compares the code on both screens. A stale decision cannot approve a new request. */
    fun decide(endpoint: String, code: String, matches: Boolean) {
        val current = requests.value
        if (!listening || current[endpoint] != code || !requests.compareAndSet(current, current - endpoint)) return
        if (matches) {
            approved.add(endpoint)
            client.acceptConnection(endpoint, payloads).addOnFailureListener { approved.remove(endpoint) }
        } else {
            client.rejectConnection(endpoint)
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (!listening || endpointId !in connected) return
            val bytes = payload.asBytes() ?: return
            if (!_events.tryEmit(MeshEvent.Received(endpointId, bytes))) SafeLogger.w(TAG) { "mesh inbound buffer full; payload dropped" }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val code = info.authenticationDigits.orEmpty()
            if (!listening || code.isBlank() || requests.value.size >= MAX_REQUESTS || endpointId in connected) {
                client.rejectConnection(endpointId)
            } else {
                requests.update { it + (endpointId to code) }
            }
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            pending.remove(endpointId)
            requests.update { it - endpointId }
            val confirmed = approved.remove(endpointId)
            if (listening && confirmed && resolution.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                connected += endpointId
                _events.tryEmit(MeshEvent.Connected(endpointId))
            }
        }

        override fun onDisconnected(endpointId: String) {
            approved.remove(endpointId)
            requests.update { it - endpointId }
            if (connected.remove(endpointId)) _events.tryEmit(MeshEvent.Disconnected(endpointId))
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (!listening || info.serviceId != SERVICE_ID || endpointId in connected || !pending.add(endpointId)) return
            // Both sides discover each other; the lexically smaller name dials so only one connection forms.
            if (localName > info.endpointName) {
                pending.remove(endpointId)
                return
            }
            client.requestConnection(localName, endpointId, lifecycle).addOnFailureListener {
                pending.remove(endpointId)
                SafeLogger.d(TAG) { "mesh connection request failed: ${(it as? ApiException)?.statusCode}" }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            pending.remove(endpointId)
        }
    }

    override suspend fun start() {
        listening = true
        localName = ByteArray(NAME_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val strategy = Strategy.P2P_CLUSTER
        client.startAdvertising(localName, SERVICE_ID, lifecycle, AdvertisingOptions.Builder().setStrategy(strategy).build()).await()
        client.startDiscovery(SERVICE_ID, discovery, DiscoveryOptions.Builder().setStrategy(strategy).build()).await()
        SafeLogger.i(TAG) { "mesh advertising + discovery started" }
    }

    override suspend fun stop() {
        listening = false
        requests.value = emptyMap()
        approved.clear()
        client.stopDiscovery()
        client.stopAdvertising()
        client.stopAllEndpoints()
        connected.toList().forEach { _events.tryEmit(MeshEvent.Disconnected(it)) }
        connected.clear()
        pending.clear()
    }

    override suspend fun send(endpointId: String, bytes: ByteArray): Boolean {
        require(bytes.size <= MeshTransport.MAX_PAYLOAD) { "payload exceeds the Nearby BYTES limit" }
        if (endpointId !in connected) return false
        return try {
            client.sendPayload(endpointId, Payload.fromBytes(bytes)).await()
            true
        } catch (e: ApiException) {
            SafeLogger.d(TAG) { "mesh send failed: ${e.statusCode}" }
            false
        }
    }

    private companion object {
        const val SERVICE_ID = "com.aether.mesh.v1"
        const val MAX_REQUESTS = 4
        const val NAME_BYTES = 8
        const val EVENT_BUFFER = 256
        const val TAG = "NearbyMesh"
    }
}
