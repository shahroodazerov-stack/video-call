package com.aether.app.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** The Tor client really starts inside the packaged app and speaks SOCKS. Needs no route to the Tor network. */
@RunWith(AndroidJUnit4::class)
class EmbeddedTorTest {
    @Test
    fun startsAndAnswersOnItsSocksPort() {
        val tor = EmbeddedTor(InstrumentationRegistry.getInstrumentation().targetContext)
        val port = tor.port(START_MILLIS)
        assertNotNull("Tor opened no SOCKS port", port)
        Socket(InetAddress.getByName("127.0.0.1"), port!!).use { socks ->
            socks.soTimeout = START_MILLIS.toInt()
            socks.getOutputStream().write(byteArrayOf(5, 1, 0))
            val reply = ByteArray(2)
            var read = 0
            while (read < reply.size) read += socks.getInputStream().read(reply, read, reply.size - read).also { check(it > 0) }
            assertArrayEquals(byteArrayOf(5, 0), reply)
        }
    }

    @Test
    fun theSnowflakeClientRunsFromThePackage() {
        val client = SnowflakeClient.start(InstrumentationRegistry.getInstrumentation().targetContext)
        assertNotNull("the Snowflake client did not start listening", client)
        client!!.stop()
    }

    private companion object {
        const val START_MILLIS = 90_000L
    }
}
