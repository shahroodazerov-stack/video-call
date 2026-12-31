package com.aether.core.network.server

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RelayTunnelRouteTest {
    @Test
    fun `calls dial the gateway directly even when texts go through Tor`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { gateway ->
            val onion = "a".repeat(56) + ".onion"
            val code = ServerCode("A".repeat(43), listOf("127.0.0.1", onion), gateway.localPort)
            // A client whose resolver must not be asked: with an onion address it answers with a stand-in.
            val client = OkHttpClient.Builder().dns { error("resolved through the Tor client") }.build()
            val tunnel = LocalRelayTunnel(code, client)
            val port = tunnel.url.substringAfter("turn:127.0.0.1:").substringBefore('?').toInt()
            gateway.soTimeout = 10_000
            Socket(loopback, port).use { gateway.accept().use { assertEquals(true, it.isConnected) } }
        }
    }
}
