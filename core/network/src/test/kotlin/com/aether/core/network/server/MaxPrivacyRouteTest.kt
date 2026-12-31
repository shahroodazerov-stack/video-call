package com.aether.core.network.server

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MaxPrivacyRouteTest {
    @Test
    fun `no route sockets never connect`() {
        ServerSocket(0).use { server ->
            assertThrows(IOException::class.java) {
                NoRoute.createSocket().connect(InetSocketAddress("127.0.0.1", server.localPort), 1_000)
            }
            assertThrows(IOException::class.java) { NoRoute.createSocket("127.0.0.1", server.localPort) }
        }
    }

    @Test
    fun `a URL connection nobody configured goes nowhere`() {
        val before = ProxySelector.getDefault()
        ProxySelector.setDefault(DeadProxy)
        try {
            // A documentation address: whatever is dialled, it must be the dead port and not this.
            val connection = URI("http://192.0.2.1/model.zip").toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 2_000
            assertThrows(IOException::class.java) { connection.responseCode }
            assertEquals("127.0.0.1", DeadProxy.select(null).single().address().let { (it as InetSocketAddress).hostString })
        } finally {
            ProxySelector.setDefault(before)
        }
    }
}
