package com.aether.app.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

    /** Speaks to the client the way Tor does, up to the point where it says it is listening. */
    @Test
    fun theSnowflakeClientRunsFromThePackage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val builder = ProcessBuilder(snowflakeProgram(context))
        builder.environment().putAll(
            mapOf(
                "TOR_PT_MANAGED_TRANSPORT_VER" to "1",
                "TOR_PT_CLIENT_TRANSPORTS" to "snowflake",
                "TOR_PT_STATE_LOCATION" to context.cacheDir.resolve("pt").path,
                "TOR_PT_EXIT_ON_STDIN_CLOSE" to "1",
            ),
        )
        val process = builder.start()
        try {
            val lines = process.inputStream.bufferedReader().lineSequence().takeWhile { it != "CMETHODS DONE" }.toList()
            assertTrue(lines.toString(), lines.any { it.startsWith("CMETHOD snowflake socks5 127.0.0.1:") })
        } finally {
            process.destroy()
        }
    }

    private companion object {
        const val START_MILLIS = 90_000L
    }
}
