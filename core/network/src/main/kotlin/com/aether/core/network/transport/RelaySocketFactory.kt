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
 * Per WebSocket upgrade. Retain the client's network binding and TLS stack. Constrained setup
 * and scarce established sessions request Linux's bounded linear retries for thin streams.
 * The kernel still owns congestion control, ACKs, retransmissions and the ultimate timeout.
 */
internal class RelaySocketFactory(
    private val delegate: SocketFactory,
    private val constrainedSetup: Boolean = false,
    private val segment: (Socket) -> Unit = ::boundSegment,
    private val tune: (Socket, Boolean) -> Unit = ::linearRetries,
) : SocketFactory() {
    private val sockets = WeakHashMap<Socket, Boolean>()

    private fun track(socket: Socket): Socket = synchronized(sockets) {
        // Only before connect can the local receive MSS be advertised in the SYN.
        val preparing = constrainedSetup && !socket.isConnected && !socket.isClosed
        if (preparing) {
            segment(socket)
            // The first application send occurs only after TLS and the HTTP upgrade.
            // Request bounded thin-stream retries in time for those flights too.
            tune(socket, true)
        }
        sockets[socket] = preparing
        socket
    }

    fun update(scarce: Boolean) = synchronized(sockets) {
        for (entry in sockets.entries) {
            val socket = entry.key
            if (!socket.isConnected || socket.isClosed || entry.value == scarce) continue
            tune(socket, scarce)
            entry.setValue(scarce)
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
// Allow a typical authenticated upgrade to fit in one segment while bounding
// serialization of a single lost record below a full Ethernet-sized packet.
// The kernel still applies the peer MSS and path MTU.
private const val CONSERVATIVE_SEGMENT = 896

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
