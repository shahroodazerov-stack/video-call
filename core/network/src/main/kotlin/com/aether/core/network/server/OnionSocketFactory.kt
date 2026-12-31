package com.aether.core.network.server

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * Sockets that reach the gateway's onion service through the Tor client on this phone, whatever address they are
 * asked to connect to. There is no other way out of them: when Tor cannot make the connection, it fails.
 *
 * The onion name goes to Tor as a name, over SOCKS5 (RFC 1928), so it is never looked up anywhere else.
 */
class OnionSocketFactory(private val tor: TorSocks, private val onionHost: String, private val onionPort: Int) :
    SocketFactory() {
    init {
        require(onionHost.endsWith(".onion") && onionHost.length <= MAX_NAME) { "not an onion address" }
    }

    override fun createSocket(): Socket = OnionSocket()

    override fun createSocket(host: String?, port: Int): Socket = connected()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = connected()

    override fun createSocket(host: InetAddress?, port: Int): Socket = connected()

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        connected()

    // The endpoint is ignored: an OnionSocket has one destination, so this one only stands in for it.
    private fun connected(): Socket = OnionSocket().apply { connect(InetSocketAddress(LOOPBACK, 0), 0) }

    private inner class OnionSocket : Socket() {
        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val wait = if (timeout > 0) timeout.toLong() else START_WAIT_MS
            val socksPort = tor.port(wait) ?: run {
                close()
                throw IOException("Tor is not ready")
            }
            super.connect(InetSocketAddress(InetAddress.getByName(LOOPBACK), socksPort), timeout)
            try {
                val before = soTimeout
                soTimeout = timeout
                ask()
                soTimeout = before
            } catch (e: IOException) {
                close()
                throw e
            }
        }

        private fun ask() {
            val input = DataInputStream(getInputStream())
            val output = getOutputStream()
            output.write(byteArrayOf(VERSION, 1, NO_AUTH))
            output.flush()
            if (input.readByte() != VERSION || input.readByte() != NO_AUTH) throw IOException("not a SOCKS proxy")
            val name = onionHost.toByteArray(Charsets.US_ASCII)
            val to = byteArrayOf((onionPort shr Byte.SIZE_BITS).toByte(), onionPort.toByte())
            output.write(byteArrayOf(VERSION, CONNECT, 0, BY_NAME, name.size.toByte()) + name + to)
            output.flush()
            val head = ByteArray(REPLY_HEAD).also(input::readFully)
            if (head[0] != VERSION || head[1] != OK) throw IOException("Tor could not connect (${head[1]})")
            // The address Tor bound for us, which nothing needs, has to be read before the gateway's first byte.
            val length = when (head[REPLY_HEAD - 1]) {
                IPV4 -> IPV4_LENGTH
                IPV6 -> IPV6_LENGTH
                BY_NAME -> input.readUnsignedByte()
                else -> throw IOException("unreadable SOCKS reply")
            }
            input.readFully(ByteArray(length + 2))
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MAX_NAME = 255
        const val START_WAIT_MS = 120_000L
        const val VERSION: Byte = 5
        const val NO_AUTH: Byte = 0
        const val CONNECT: Byte = 1
        const val OK: Byte = 0
        const val IPV4: Byte = 1
        const val BY_NAME: Byte = 3
        const val IPV6: Byte = 4
        const val REPLY_HEAD = 4
        const val IPV4_LENGTH = 4
        const val IPV6_LENGTH = 16
    }
}
