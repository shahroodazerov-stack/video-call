package com.aether.core.network.chaos

import com.aether.core.network.transport.FrameConnection
import com.aether.core.network.transport.FrameConnector
import com.aether.core.network.transport.LocalFramePipe
import com.aether.core.network.transport.TransportException
import com.aether.core.network.transport.TransportKind
import com.aether.core.network.transport.TransportUnavailableException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChaosNetworkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() = scope.cancel()

    /** Echo server on the far end of an in-memory pipe. */
    private fun echo(pipe: LocalFramePipe) = scope.launch {
        for (frame in pipe.server.incoming) pipe.server.send(frame)
    }

    @Test
    fun `same seed reproduces the same loss and reset pattern`() {
        fun run(seed: Long): Pair<Long, List<Boolean>> {
            val net = ChaosNetwork(ChaosConfig.SURVIVAL.withResets(0.1).seeded(seed).scaled(1e-6))
            repeat(500) { net.uplink.schedule(100) }
            return net.uplink.retransmits to List(200) { net.drawReset() }
        }
        assertEquals(run(7), run(7))
        val (retransmits, resets) = run(7)
        assertTrue(retransmits in 120L..220L, "≈25 % loss with geometric retries: $retransmits")
        assertTrue(resets.count { it } in 8..35)
        assertTrue(run(8) != run(7))
    }

    @Test
    fun `frames stay ordered and are clocked at the link rate`(): Unit = runBlocking {
        val net = ChaosNetwork(ChaosConfig.EDGE_2G.copy(jitterMillis = 300).withLoss(0.25).scaled(0.02))
        val pipe = LocalFramePipe()
        echo(pipe)
        val chaos = ChaosFrameConnection(pipe.client, net)
        val start = net.time.nowMillis()
        val frames = List(40) { i -> ByteArray(100) { i.toByte() } }
        frames.forEach { chaos.send(it) }
        val received = withTimeout(30_000) { List(frames.size) { chaos.incoming.receive() } }
        val elapsed = net.time.nowMillis() - start

        assertEquals(frames.map { it[0] }, received.map { it[0] })
        // 40 × (100 + 66) bytes at 32 kbps ≈ 1.66 s each way, plus 2 × 400 ms latency.
        assertTrue(elapsed > 2 * 1_600 + 800, "virtual elapsed $elapsed ms")
        chaos.close("done")
        assertFalse(chaos.isOpen)
    }

    @Test
    fun `resets break the connection for both directions`(): Unit = runBlocking {
        val net = ChaosNetwork(ChaosConfig.UMTS_3G.withResets(1.0).scaled(0.01))
        val pipe = LocalFramePipe()
        val chaos = ChaosFrameConnection(pipe.client, net)
        // The reset strikes when the frame reaches the other side, not when it is handed to the socket.
        chaos.send(byteArrayOf(1))
        val closedBy = withTimeout(10_000) { runCatching { chaos.incoming.receive() }.exceptionOrNull() }
        assertTrue(closedBy is TransportException, "incoming fails with the reset: $closedBy")
        assertFalse(chaos.isOpen)
        // fail() closes the visible channel first, then the real socket on the chaos thread: wait for that teardown.
        withTimeout(1_000) { while (pipe.client.isOpen) delay(5) }
        assertFalse(pipe.client.isOpen, "the real socket is torn down too")
        assertTrue(runCatching { chaos.send(byteArrayOf(2)) }.exceptionOrNull() is TransportException)
        assertTrue(withTimeout(1_000) { pipe.server.incoming.receiveCatching() }.isClosed, "the reset frame never arrived")
    }

    @Test
    fun `airplane flaps kill live connections and refuse new ones while down`(): Unit = runBlocking {
        val net = ChaosNetwork(ChaosConfig.UMTS_3G.withFlaps(FlapSchedule(upMillis = 2_000, downMillis = 2_000)).scaled(0.75))
        val inner = object : FrameConnector {
            override val kind = TransportKind.LOCAL

            override suspend fun connect(bearerToken: String): FrameConnection = LocalFramePipe().also { echo(it) }.client
        }
        val connector = ChaosConnectorDecorator { net }.decorate(inner)
        val connection = connector.connect("token")
        assertTrue(connection.isOpen)
        val closedBy = withTimeout(10_000) { runCatching { connection.incoming.receive() }.exceptionOrNull() }
        assertTrue(closedBy is TransportException, "connection dropped when the radio went down: $closedBy")
        assertTrue(net.isDown())
        assertThrows(TransportUnavailableException::class.java) { runBlocking { connector.connect("token") } }
        withTimeout(10_000) { while (net.isDown()) delay(10) }
        assertTrue(connector.connect("token").isOpen)
        assertTrue(ChaosConnectorDecorator { null }.decorate(inner).connect("t") !is ChaosFrameConnection)
    }

    @Test
    fun `interceptor adds latency, resets and outages to OkHttp calls`() {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse.Builder().body("x".repeat(2_000)).build()) }
            var net: ChaosNetwork? = ChaosNetwork(ChaosConfig.HIGH_LATENCY.scaled(0.05))
            val client = OkHttpClient.Builder().addNetworkInterceptor(ChaosNetworkInterceptor { net }).build()
            val call = { client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.body.string() } }

            val start = net!!.time.nowMillis()
            assertEquals(2_000, call().length)
            assertTrue(net!!.time.nowMillis() - start >= 1_600, "two one-way latencies of 800 ms")

            net = ChaosNetwork(ChaosConfig.HIGH_LATENCY.withResets(1.0).scaled(0.05))
            assertThrows(IOException::class.java) { call() }
            net = ChaosNetwork(ChaosConfig.HIGH_LATENCY.withFlaps(FlapSchedule(1, 1_000_000)).scaled(0.05))
            Thread.sleep(5)
            assertThrows(IOException::class.java) { call() }
            net = null
            assertEquals(2_000, call().length)
        }
    }
}
