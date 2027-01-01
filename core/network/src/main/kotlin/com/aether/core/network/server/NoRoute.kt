package com.aether.core.network.server

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Sockets that never connect, for when no permitted route exists. */
object NoRoute : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress?) = refuse()

        override fun connect(endpoint: SocketAddress?, timeout: Int) = refuse()
    }

    override fun createSocket(host: String?, port: Int): Socket = refuse()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = refuse()

    override fun createSocket(host: InetAddress?, port: Int): Socket = refuse()

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        refuse()

    private fun refuse(): Nothing = throw IOException("no permitted route")
}
