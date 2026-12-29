package com.aether.core.network.transport

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aether.core.common.log.SafeLogger
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.WeakHashMap
import javax.net.SocketFactory

/**
 * Per WebSocket upgrade. Retain the client's network binding and TLS stack. Only scarce
 * established sessions request Linux's bounded linear retries for thin streams.
 * The kernel still owns congestion control, ACKs, retransmissions and the ultimate timeout.
 */
internal class RelaySocketFactory(
    private val delegate: SocketFactory,
    constrainedSetup: Boolean = false,
    private val segment: (Socket) -> Unit = if (constrainedSetup) ::boundSegment else ::interactiveSegment,
    private val tune: (Socket, Boolean) -> Unit = ::linearRetries,
) : SocketFactory() {
    private class State(var scarce: Boolean = false, var restoreNagle: Boolean = false)

    private val sockets = WeakHashMap<Socket, State>()

    private fun track(socket: Socket): Socket = synchronized(sockets) {
        // Only before connect can the local receive MSS be advertised in the SYN.
        if (!socket.isConnected && !socket.isClosed) segment(socket)
        sockets[socket] = State()
        socket
    }

    /** Snapshot only unconnected sockets. A replacement route cannot inherit another socket's wait. */
    fun connecting(): List<Socket> = synchronized(sockets) {
        sockets.keys.filter { !it.isClosed && !it.isConnected }
    }

    fun update(scarce: Boolean) = synchronized(sockets) {
        for (entry in sockets.entries) {
            val socket = entry.key
            val state = entry.value
            if (!socket.isConnected || socket.isClosed || state.scarce == scarce) continue
            tune(socket, scarce)
            updateDelay(socket, state, scarce)
            state.scarce = scarce
        }
    }

    // An interactive reply can be smaller than one segment. Do not leave it
    // waiting on an unrelated small control write for an entire slow RTT.
    private fun updateDelay(socket: Socket, state: State, scarce: Boolean) {
        try {
            if (scarce && !socket.tcpNoDelay) {
                socket.tcpNoDelay = true
                state.restoreNagle = true
            } else if (!scarce && state.restoreNagle) {
                socket.tcpNoDelay = false
                state.restoreNagle = false
            }
        } catch (_: IOException) {
            SafeLogger.d("RelaySocket") { "Unable to adjust TCP delay" }
        }
    }

    override fun createSocket(): Socket = track(delegate.createSocket())

    override fun createSocket(host: String, port: Int): Socket = track(delegate.createSocket(host, port))

    override fun createSocket(host: InetAddress, port: Int): Socket = track(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, local: InetAddress?, localPort: Int): Socket =
        track(delegate.createSocket(host, port, local, localPort))

    override fun createSocket(host: InetAddress, port: Int, local: InetAddress?, localPort: Int): Socket =
        track(delegate.createSocket(host, port, local, localPort))
}

// Linux UAPI <linux/tcp.h>. Android's OsConstants does not expose this optional setting.
private const val TCP_THIN_LINEAR_TIMEOUTS = 16
private const val TCP_MAXSEG = 2
private const val TCP_CORK = 3

// Linux releases partial writes after at most 200 ms even while corked.
// Release explicitly before waiting for the gateway authorization status.
internal fun packRelayHandshake(socket: Socket, enabled: Boolean) =
    setTcpOption(socket, TCP_CORK, if (enabled) 1 else 0)

// Allow a typical authenticated upgrade to fit in one segment while bounding
// serialization of a single lost record below a full Ethernet-sized packet.
// The kernel still applies the peer MSS and path MTU.
private const val CONSERVATIVE_SEGMENT = 896

// Initial WebSocket connections may outlive the original healthy path. Limit
// the size of one TCP retransmission on this interactive transport only.
private const val INTERACTIVE_SEGMENT = 536

private fun interactiveSegment(socket: Socket) = setTcpOption(socket, TCP_MAXSEG, INTERACTIVE_SEGMENT)

private fun boundSegment(socket: Socket) = setTcpOption(socket, TCP_MAXSEG, CONSERVATIVE_SEGMENT)

private fun linearRetries(socket: Socket, enabled: Boolean) = setTcpOption(socket, TCP_THIN_LINEAR_TIMEOUTS, if (enabled) 1 else 0)

private fun setTcpOption(socket: Socket, option: Int, value: Int) {
    // Older Android releases can share descriptor ownership with the caller.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    try {
        // SocketFactory can return a lazy socket. Reading its buffer size creates the
        // underlying descriptor without binding, sending a packet or choosing a route.
        if (!socket.isConnected && socket.receiveBufferSize <= 0) return
        // fromSocket duplicates the descriptor. Closing the duplicate leaves OkHttp's socket open.
        ParcelFileDescriptor.fromSocket(socket)?.use { descriptor ->
            Os.setsockoptInt(descriptor.fileDescriptor, OsConstants.IPPROTO_TCP, option, value)
        }
    } catch (_: ErrnoException) {
        SafeLogger.d("RelaySocket") { "Kernel declined TCP hint" }
    } catch (_: IOException) {
        SafeLogger.d("RelaySocket") { "Socket unavailable for TCP hint" }
    }
}
