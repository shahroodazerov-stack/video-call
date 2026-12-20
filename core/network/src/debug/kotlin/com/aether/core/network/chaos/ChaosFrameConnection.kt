package com.aether.core.network.chaos

import com.aether.core.network.transport.FrameConnection
import com.aether.core.network.transport.FrameConnector
import com.aether.core.network.transport.FrameConnectorDecorator
import com.aether.core.network.transport.TransportException
import com.aether.core.network.transport.TransportUnavailableException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Socket wrapper of the chaos simulator: every frame in either direction pays serialization at the link rate,
 * latency/jitter and loss recovery, stays in order (the [FrameConnection] contract is a reliable stream), and may
 * trigger a connection reset when it arrives (frames that arrived before the reset are delivered; the ones behind it
 * are lost with the connection, whose queued bytes stop occupying the radio). A scheduled airplane flap kills the
 * connection the moment the radio goes down.
 */
class ChaosFrameConnection(private val inner: FrameConnection, private val network: ChaosNetwork) : FrameConnection {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val toServer = Channel<Pair<ByteArray, Double>>(Channel.UNLIMITED)
    private val toClient = Channel<Pair<ByteArray, Double>>(Channel.UNLIMITED)
    private val _incoming = Channel<ByteArray>(Channel.UNLIMITED)

    @Volatile private var open = true

    override val kind = inner.kind
    override val incoming: ReceiveChannel<ByteArray> = _incoming
    override val isOpen: Boolean get() = open && inner.isOpen

    init {
        scope.launch {
            for ((frame, at) in toServer) {
                network.time.sleepUntil(at)
                if (network.drawReset()) {
                    fail(TransportException("chaos: connection reset"))
                    return@launch
                }
                try {
                    inner.send(frame)
                } catch (e: IOException) {
                    fail(e)
                }
            }
        }
        scope.launch {
            try {
                for (frame in inner.incoming) {
                    toClient.send(frame to network.downlink.schedule(frame.size.toLong()).deliverAt)
                }
                toClient.close()
            } catch (e: IOException) {
                toClient.close(e)
            }
        }
        scope.launch {
            try {
                for ((frame, at) in toClient) {
                    network.time.sleepUntil(at)
                    // The reset is drawn as the frame arrives, so every frame clocked in before it was delivered (a burst
                    // the server wrote at once does not all die with a reset drawn while reading it off the socket).
                    if (network.drawReset()) {
                        fail(TransportException("chaos: connection reset by peer"))
                        return@launch
                    }
                    _incoming.send(frame)
                }
                _incoming.close()
            } catch (e: IOException) {
                _incoming.close(e)
            }
        }
        if (network.config.flaps != null) {
            scope.launch {
                while (isActive) {
                    if (network.isDown()) fail(TransportException("chaos: airplane mode"))
                    delay(FLAP_POLL_MS)
                }
            }
        }
    }

    override suspend fun send(frame: ByteArray) {
        if (!isOpen) throw TransportException("chaos: connection closed")
        if (network.isDown()) {
            val error = TransportException("chaos: airplane mode")
            fail(error)
            throw error
        }
        val slot = synchronized(lock) {
            network.uplink.schedule(frame.size.toLong()).also { toServer.trySend(frame to it.deliverAt) }
        }
        // Backpressure: the caller is blocked while its bytes are still being clocked out at the link rate.
        network.time.sleepUntil(slot.sentAt)
    }

    override fun close(reason: String) {
        if (open) network.connectionDropped()
        open = false
        _incoming.close()
        toServer.close()
        scope.cancel()
        inner.close(reason)
    }

    private fun fail(cause: IOException) {
        if (!open) return
        open = false
        network.connectionDropped()
        // Fail the visible channel before touching the real socket, whose orderly close would race ahead of it.
        _incoming.close(cause)
        toServer.close()
        scope.cancel()
        inner.close("chaos: ${cause.message}")
    }

    private companion object {
        const val FLAP_POLL_MS = 20L
    }
}

/** Wraps connectors so every relay connection runs through the current [ChaosNetwork] (none = passthrough). */
class ChaosConnectorDecorator(private val network: () -> ChaosNetwork?) : FrameConnectorDecorator {
    override fun decorate(connector: FrameConnector): FrameConnector = object : FrameConnector {
        override val kind = connector.kind

        override suspend fun connect(bearerToken: String): FrameConnection {
            val net = network() ?: return connector.connect(bearerToken)
            if (net.isDown()) throw TransportUnavailableException("chaos: airplane mode")
            // The handshake costs one round trip on the simulated link.
            net.time.sleepUntil(net.uplink.schedule(HANDSHAKE_BYTES).deliverAt)
            val connection = connector.connect(bearerToken)
            net.time.sleepUntil(net.downlink.schedule(HANDSHAKE_BYTES).deliverAt)
            return ChaosFrameConnection(connection, net)
        }
    }

    private companion object {
        const val HANDSHAKE_BYTES = 512L
    }
}
