package com.aether.app.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TorBridgesTest {
    @Test
    fun `every bridge is a snowflake one and Tor is told what runs it`() {
        val torrc = TorBridges.torrc("/lib/libsnowflake.so").lines().filter(String::isNotBlank)
        assertEquals("UseBridges 1", torrc[0])
        assertEquals("ClientTransportPlugin snowflake exec /lib/libsnowflake.so", torrc[1])
        assertTrue(torrc.size > 2)
        assertTrue(torrc.drop(2).all { it.startsWith("Bridge snowflake ") })
    }
}
