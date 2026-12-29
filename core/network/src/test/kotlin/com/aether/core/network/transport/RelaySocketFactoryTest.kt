package com.aether.core.network.transport

import java.net.ServerSocket
import javax.net.SocketFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RelaySocketFactoryTest {
    @Test
    fun requestSegmentsOnlyBeforeConnectingEitherRelayRoute() {
        val changes = mutableListOf<Boolean>()
        for (constrained in listOf(false, true)) {
            val factory = RelaySocketFactory(
                SocketFactory.getDefault(),
                constrained,
                segment = { changes.add(it.isConnected) },
                tune = { _, _ -> },
            )
            factory.createSocket().use { socket ->
                assertEquals(false, socket.isBound)
                assertEquals(false, socket.isClosed)
            }
        }
        assertEquals(listOf(false, false), changes)
    }

    @Test
    fun constrainedSetupLeavesRetriesAloneUntilEstablishedTraffic() {
        val changes = mutableListOf<Pair<Boolean, Boolean>>()
        val factory = RelaySocketFactory(SocketFactory.getDefault(), true, segment = {}) { socket, enabled ->
            changes.add(socket.isConnected to enabled)
        }
        ServerSocket(0).use { server ->
            factory.createSocket().use { socket ->
                assertEquals(emptyList<Pair<Boolean, Boolean>>(), changes)
                socket.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort))
                server.accept().use {
                    factory.update(true)
                    factory.update(false)
                    factory.update(false)
                }
            }
        }
        assertEquals(listOf(true to true, true to false), changes)
    }

    @Test
    fun pendingConnectObservationBelongsOnlyToTheOriginalSocket() {
        val factory = RelaySocketFactory(SocketFactory.getDefault())
        val first = factory.createSocket()
        val pending = factory.connecting()
        assertEquals(listOf(first), pending)
        first.close()
        ServerSocket(0).use { server ->
            factory.createSocket().use { next ->
                assertEquals(listOf(next), factory.connecting())
                next.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort))
                server.accept().use {
                    assertEquals(true, factory.connecting().isEmpty())
                    assertEquals(false, pending.any { it.isConnected && !it.isClosed })
                }
            }
        }
    }

    @Test
    fun scarceWritesDoNotWaitForTinyControlAcksAndRestoreTheDelegateSetting() {
        val factory = RelaySocketFactory(SocketFactory.getDefault(), segment = {}) { _, _ -> }
        ServerSocket(0).use { server ->
            for (original in listOf(false, true)) {
                factory.createSocket().use { socket ->
                    socket.tcpNoDelay = original
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort))
                    server.accept().use {
                        factory.update(true)
                        assertEquals(true, socket.tcpNoDelay)
                        factory.update(false)
                        assertEquals(original, socket.tcpNoDelay)
                    }
                }
            }
        }
    }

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
