package com.aether.core.sync.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import com.aether.core.common.log.SafeLogger
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Play-Services-free offline mesh transport built solely on standard Android Bluetooth RFCOMM (SPP) and
 * Wi-Fi Direct / local LAN TCP sockets — zero `com.google.android.gms` dependency so offline multi-hop DTN
 * works on de-Googled phones and in regions where Google Play Services are blocked.
 *
 * Each stream link frames payloads as `[4-byte big-endian length][payload bytes]` capped at
 * [MeshTransport.MAX_PAYLOAD].
 */
class PlatformDtnMeshTransport(
    private val context: Context?,
    private val bindAddress: InetAddress? = null,
    private val tcpPort: Int = 0,
) : MeshTransport {
    private val _events = MutableSharedFlow<MeshEvent>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val events: SharedFlow<MeshEvent> = _events.asSharedFlow()

    private val links = ConcurrentHashMap<String, PeerLink>()
    private val seq = AtomicInteger(0)
    private var scope: CoroutineScope? = null
    private var tcpServer: ServerSocket? = null
    private var btServer: BluetoothServerSocket? = null
    private var p2pChannel: WifiP2pManager.Channel? = null

    /** Bound TCP port for Wi-Fi Direct / local LAN peer links (`0` when not listening). */
    val boundTcpPort: Int get() = tcpServer?.localPort ?: 0

    override suspend fun start() = withContext(Dispatchers.IO) {
        if (scope != null) return@withContext
        val runtime = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = runtime
        startTcpAcceptLoop(runtime)
        startBluetoothAcceptLoop(runtime)
        startWifiP2pDiscovery()
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        val current = scope ?: return@withContext
        scope = null
        runCatching { tcpServer?.close() }
        tcpServer = null
        runCatching { btServer?.close() }
        btServer = null
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                p2pChannel?.close()
            }
        }
        p2pChannel = null
        links.values.forEach { it.close() }
        links.clear()
        current.cancel()
    }

    override suspend fun send(endpointId: String, bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        if (bytes.isEmpty() || bytes.size > MeshTransport.MAX_PAYLOAD) return@withContext false
        val link = links[endpointId] ?: return@withContext false
        link.writeFrame(bytes)
    }

    /** Connects to a Wi-Fi Direct Group Owner or local peer socket and registers it as a mesh endpoint. */
    suspend fun connectTcpPeer(host: String, port: Int): String? = withContext(Dispatchers.IO) {
        val runtime = scope ?: return@withContext null
        try {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.tcpNoDelay = true
            val id = "tcp-${seq.incrementAndGet()}"
            attachLink(runtime, id, socket.getInputStream(), socket.getOutputStream(), socket)
            id
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "could not open Wi-Fi Direct TCP peer socket" }
            null
        }
    }

    /** Connects to a bonded Bluetooth device via insecure RFCOMM SPP (no Play Services required). */
    @SuppressLint("MissingPermission")
    suspend fun connectBluetooth(address: String): String? = withContext(Dispatchers.IO) {
        val runtime = scope ?: return@withContext null
        val adapter = bluetoothAdapter() ?: return@withContext null
        try {
            val device = adapter.getRemoteDevice(address)
            val socket: BluetoothSocket = device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUID)
            socket.connect()
            val id = "bt-${seq.incrementAndGet()}"
            attachLink(runtime, id, socket.inputStream, socket.outputStream, socket)
            id
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "Bluetooth RFCOMM connect failed" }
            null
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "Bluetooth permission missing for RFCOMM connect" }
            null
        } catch (e: IllegalArgumentException) {
            SafeLogger.w(TAG, e) { "invalid Bluetooth peer address" }
            null
        }
    }

    private fun startTcpAcceptLoop(runtime: CoroutineScope): Job? {
        val server = try {
            ServerSocket(tcpPort, BACKLOG, bindAddress)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "unable to bind local DTN TCP listener" }
            return null
        }
        tcpServer = server
        return runtime.launch {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                client.tcpNoDelay = true
                val id = "tcp-${seq.incrementAndGet()}"
                attachLink(runtime, id, client.getInputStream(), client.getOutputStream(), client)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothAcceptLoop(runtime: CoroutineScope) {
        val adapter = bluetoothAdapter() ?: return
        if (!adapter.isEnabled) return
        val server = try {
            adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "Bluetooth RFCOMM listener unavailable" }
            return
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "Bluetooth permission missing for RFCOMM listener" }
            return
        }
        btServer = server
        runtime.launch {
            while (scope != null) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                val id = "bt-${seq.incrementAndGet()}"
                attachLink(runtime, id, client.inputStream, client.outputStream, client)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiP2pDiscovery() {
        val appContext = context ?: return
        val manager = runCatching {
            appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }.getOrNull() ?: return
        val channel = runCatching {
            manager.initialize(appContext, appContext.mainLooper, null)
        }.getOrNull() ?: return
        p2pChannel = channel
        try {
            manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = SafeLogger.d(TAG) { "Wi-Fi Direct peer discovery active" }
                override fun onFailure(reason: Int) = SafeLogger.d(TAG) { "Wi-Fi Direct discovery unavailable ($reason)" }
            })
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "Wi-Fi Direct discovery permission missing" }
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val appContext = context ?: return null
        val manager = runCatching {
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }.getOrNull()
        return manager?.adapter
    }

    private fun attachLink(
        runtime: CoroutineScope,
        endpointId: String,
        input: InputStream,
        output: OutputStream,
        closeable: Closeable,
    ) {
        val link = PeerLink(DataInputStream(input), DataOutputStream(output), closeable)
        links[endpointId] = link
        _events.tryEmit(MeshEvent.Connected(endpointId))
        runtime.launch {
            try {
                readFrames(endpointId, link)
            } finally {
                links.remove(endpointId)?.close()
                _events.tryEmit(MeshEvent.Disconnected(endpointId))
            }
        }
    }

    private suspend fun readFrames(endpointId: String, link: PeerLink) {
        while (true) {
            val payload = link.readFrame() ?: break
            _events.emit(MeshEvent.Received(endpointId, payload))
        }
    }

    private class PeerLink(
        private val input: DataInputStream,
        private val output: DataOutputStream,
        private val closeable: Closeable,
    ) : Closeable {
        private val writeLock = Any()

        fun writeFrame(bytes: ByteArray): Boolean = synchronized(writeLock) {
            try {
                output.writeInt(bytes.size)
                output.write(bytes)
                output.flush()
                true
            } catch (_: IOException) {
                false
            }
        }

        fun readFrame(): ByteArray? = try {
            val length = input.readInt()
            if (length <= 0 || length > MeshTransport.MAX_PAYLOAD) {
                null
            } else {
                ByteArray(length).also { input.readFully(it) }
            }
        } catch (_: IOException) {
            null
        }

        override fun close() {
            runCatching { closeable.close() }
        }
    }

    companion object {
        private const val TAG = "PlatformDtnMesh"
        private const val SERVICE_NAME = "AetherDTN"
        val SERVICE_UUID: UUID = UUID.fromString("8a3e7f10-4b2c-4d9e-9c1a-7e3f5b2d8a01")
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val BACKLOG = 8
        private const val EVENT_BUFFER = 64
    }
}
