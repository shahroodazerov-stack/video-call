package com.aether.core.network.server

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class OnionSocketFactoryTest {
    private val onion = "a".repeat(56) + ".onion"

    /** A SOCKS proxy that notes what it was asked for, answers with [code] and then says hello. */
    private fun proxy(code: Int, asked: StringBuilder): ServerSocket {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                input.readFully(ByteArray(3))
                output.write(byteArrayOf(5, 0))
                input.readFully(ByteArray(4))
                val name = ByteArray(input.readUnsignedByte()).also(input::readFully)
                asked.append(String(name)).append(':').append(input.readUnsignedShort())
                output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
                output.write("hello".toByteArray())
                output.flush()
            }
        }
        return server
    }

    @Test
    fun `any address is reached as the onion name through the proxy`() {
        val asked = StringBuilder()
        proxy(0, asked).use { server ->
            val socket = OnionSocketFactory({ server.localPort }, onion, 8443).createSocket()
            // A documentation address that nothing answers: it must not be what is dialled.
            socket.connect(InetSocketAddress("192.0.2.1", 1), 5_000)
            socket.use { assertEquals("hello", String(it.getInputStream().readNBytes(5))) }
        }
        assertEquals("$onion:8443", asked.toString())
    }

    @Test
    fun `a connection Tor cannot make fails`() {
        proxy(4, StringBuilder()).use { server ->
            val factory = OnionSocketFactory({ server.localPort }, onion, 8443)
            assertThrows(IOException::class.java) { factory.createSocket("gateway", 8443) }
        }
    }

    @Test
    fun `while Tor is not ready nothing is dialled`() {
        val factory = OnionSocketFactory({ null }, onion, 8443)
        assertThrows(IOException::class.java) { factory.createSocket().connect(InetSocketAddress("192.0.2.1", 1), 100) }
    }

    @Test
    fun `only onion names are accepted`() {
        assertThrows(IllegalArgumentException::class.java) { OnionSocketFactory({ 9050 }, "example.com", 443) }
    }
}
