package com.aether.core.network.http

import com.aether.core.common.log.SafeLogger
import com.aether.core.network.metering.BandwidthMeter
import com.aether.core.network.metering.MeteredHttpClient
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.transport.StealthConnector
import com.aether.core.network.transport.StealthHttpClient
import java.util.concurrent.Executor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.chromium.net.CronetEngine

/** Supplies a Cronet engine, or null when it cannot be created on this device. */
fun interface CronetEngineSource {
    suspend fun createOrNull(): CronetEngine?
}

/**
 * Chooses the HTTP engine once per process: Cronet (QUIC/HTTP3, 0-RTT) when the Play Services provider loads,
 * OkHttp (HTTP/2 over TLS) otherwise. Both enforce the same pins. The Cronet engine is also handed to the relay
 * transport for its HTTP/3 bidirectional stream (Phase 063).
 *
 * When [stealthPool] and [stealthConnector] are wired and Stealth Mode is enabled, all HTTP calls tunnel
 * through the stealth bridge without initializing Cronet or exposing the origin gateway directly.
 */
class AetherHttpStack(
    private val cronetSource: CronetEngineSource,
    val okHttp: OkHttpClient,
    private val cronetExecutor: Executor,
    /** Bandwidth meter (Phase 075): raw bodies are counted here, wire bytes by each engine's own hook. */
    private val meter: BandwidthMeter? = null,
    private val stealthPool: BridgePool? = null,
    private val stealthConnector: StealthConnector? = null,
) {
    private val mutex = Mutex()
    private var resolved = false
    private var cronet: CronetEngine? = null
    private var rawDirectClient: AetherHttpClient? = null
    private var directClient: AetherHttpClient? = null
    private val stealthWrapper: AetherHttpClient? = if (stealthPool != null && stealthConnector != null) {
        val raw = StealthHttpClient(stealthPool, stealthConnector) {
            resolve()
            checkNotNull(rawDirectClient)
        }
        meter?.let { MeteredHttpClient(raw, it) } ?: raw
    } else {
        null
    }

    /** The Cronet engine, or null when this device fell back to OkHttp. Resolves lazily, off the main thread. */
    suspend fun cronetEngine(): CronetEngine? {
        if (stealthPool?.stealthEnabled == true) return null
        resolve()
        return cronet
    }

    suspend fun client(): AetherHttpClient {
        stealthWrapper?.let { return it }
        resolve()
        return checkNotNull(directClient)
    }

    private suspend fun resolve() = mutex.withLock {
        if (resolved) return@withLock
        cronet = cronetSource.createOrNull()
        val engineClient = cronet?.let { CronetAetherClient(it, cronetExecutor, meter) } ?: OkHttpAetherClient(okHttp)
        rawDirectClient = engineClient
        directClient = meter?.let { MeteredHttpClient(engineClient, it) } ?: engineClient
        resolved = true
        SafeLogger.i(TAG) { "HTTP engine: ${directClient?.engine}" }
    }

    private companion object {
        const val TAG = "HttpStack"
    }
}
