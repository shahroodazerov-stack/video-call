package com.aether.core.network.transport

import java.net.ServerSocket
import javax.net.SocketFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RelaySocketFactoryTest {
    @Test
    fun hintsFollowScarcityOnlyOnOpenSockets() {
        val changes = mutableListOf<Boolean>()
        val factory = RelaySocketFactory(SocketFactory.getDefault()) { _, enabled -> changes.add(enabled) }
        ServerSocket(0).use { server ->
            factory.createSocket().use { socket ->
                factory.update(true)
                socket.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort))
                server.accept().use {
                    factory.update(false)
                    factory.update(true)
                    factory.update(true)
                    factory.update(false)
                }
            }
            factory.update(true)
        }
        assertEquals(listOf(true, false), changes)
    }
}
