package com.aether.app.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TorBridgesTest {
    @Test
    fun `every bridge is a snowflake one and Tor is told where to reach the client`() {
        val torrc = TorBridges.torrc(4123).lines().filter(String::isNotBlank)
        assertEquals("UseBridges 1", torrc[0])
        assertEquals("ClientTransportPlugin snowflake socks5 127.0.0.1:4123", torrc[1])
        assertTrue(torrc.size > 2)
        assertTrue(torrc.drop(2).all { it.startsWith("Bridge snowflake ") })
    }

    @Test
    fun `the port is read from what the client reports`() {
        val report = "VERSION 1\nCMETHOD snowflake socks5 127.0.0.1:4123\nCMETHODS DONE\n"
        assertEquals(4123, SnowflakeClient.listeningPort(report.reader().buffered()))
        assertNull(SnowflakeClient.listeningPort("VERSION 1\nCMETHOD-ERROR snowflake no\n".reader().buffered()))
    }
}
