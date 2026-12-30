package com.aether.core.network.stealth

import com.aether.core.common.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Health status tracked per stealth bridge so blocked bridges cool down automatically. */
data class BridgeHealth(
    val descriptor: BridgeDescriptor,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMillis: Long = 0L,
    val lastSuccessMillis: Long = 0L,
    val lastLatencyMillis: Long? = null,
) {
    fun available(nowMillis: Long): Boolean = nowMillis >= cooldownUntilMillis
}

/** Snapshot of stealth networking configuration and live bridge state for transport & UI. */
data class StealthState(
    val stealthEnabled: Boolean = false,
    val iranBlackoutMode: Boolean = false,
    val compactLowBandwidthEnabled: Boolean = true,
    val forceRelayCalls: Boolean = false,
    val unauthenticatedSealedSender: Boolean = true,
    val foregroundKeepalive: Boolean = false,
    val activeBridgeId: String? = null,
    val bridges: List<BridgeHealth> = emptyList(),
)

/**
 * Multi-bridge pool with automatic failover and exponential cooldown on blocked/reset bridges.
 *
 * Bridges can be REALITY VPS edges, domestic Iran NIN relays, or CDN WebSocket fronts.
 * When a bridge fails or is blocked, [recordFailure] cools it down so [selectNext] immediately
 * rotates to the highest-weighted healthy bridge without exposing any origin gateway address.
 */
class BridgePool(
    private val clock: Clock,
    initialBridges: List<BridgeDescriptor> = emptyList(),
    initialEnabled: Boolean = false,
) {
    private val _state = MutableStateFlow(
        StealthState(
            stealthEnabled = initialEnabled,
            forceRelayCalls = initialEnabled,
            bridges = initialBridges.map { BridgeHealth(it) },
        ),
    )
    val state: StateFlow<StealthState> = _state.asStateFlow()

    val stealthEnabled: Boolean get() = _state.value.stealthEnabled
    val compactLowBandwidthEnabled: Boolean
        get() = _state.value.compactLowBandwidthEnabled || _state.value.stealthEnabled || _state.value.iranBlackoutMode
    val forceRelayCalls: Boolean get() = _state.value.stealthEnabled || _state.value.forceRelayCalls
    val unauthenticatedSealedSender: Boolean get() = _state.value.unauthenticatedSealedSender

    fun setStealthEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                stealthEnabled = enabled,
                forceRelayCalls = if (enabled) true else current.forceRelayCalls,
            )
        }
    }

    fun setIranBlackoutMode(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                iranBlackoutMode = enabled,
                compactLowBandwidthEnabled = if (enabled) true else current.compactLowBandwidthEnabled,
                stealthEnabled = if (enabled) true else current.stealthEnabled,
                forceRelayCalls = if (enabled) true else current.forceRelayCalls,
                foregroundKeepalive = if (enabled) true else current.foregroundKeepalive,
            )
        }
    }

    fun setCompactLowBandwidthEnabled(enabled: Boolean) {
        _state.update { it.copy(compactLowBandwidthEnabled = enabled) }
    }

    fun setForegroundKeepalive(enabled: Boolean) {
        _state.update { it.copy(foregroundKeepalive = enabled) }
    }

    fun setUnauthenticatedSealedSender(enabled: Boolean) {
        _state.update { it.copy(unauthenticatedSealedSender = enabled) }
    }

    /** Imports and validates an `aether-bridge://v1/...` URI, replacing any existing entry with the same ID. */
    fun importBridgeUri(
        uri: String,
        operatorPubKey: ByteArray? = null,
        verifyEd25519: ((ByteArray, ByteArray, ByteArray) -> Boolean)? = null,
    ): BridgeDescriptor {
        val nowSeconds = clock.nowMillis() / MILLIS_PER_SECOND
        val descriptor = BridgeDescriptor.parseUri(uri, nowSeconds)
        if (operatorPubKey != null && verifyEd25519 != null) {
            require(descriptor.verifySignature(operatorPubKey, verifyEd25519)) { "bridge signature invalid" }
        }
        addOrReplace(descriptor)
        return descriptor
    }

    fun addOrReplace(descriptor: BridgeDescriptor) {
        _state.update { current ->
            val updated = current.bridges.filterNot { it.descriptor.id == descriptor.id } + BridgeHealth(descriptor)
            current.copy(bridges = updated)
        }
    }

    fun removeBridge(id: String) {
        _state.update { current ->
            current.copy(
                bridges = current.bridges.filterNot { it.descriptor.id == id },
                activeBridgeId = current.activeBridgeId.takeUnless { it == id },
            )
        }
    }

    /**
     * Selects the highest-priority non-expired bridge available for the next connection attempt.
     * If every bridge is in cooldown (e.g. after a full network blackout), picks the one whose
     * cooldown expires earliest so reconnection never permanently stalls.
     */
    fun selectNext(excludeIds: Set<String> = emptySet()): BridgeDescriptor? {
        val now = clock.nowMillis()
        val nowSeconds = now / MILLIS_PER_SECOND
        val valid = _state.value.bridges.filter { entry ->
            entry.descriptor.id !in excludeIds &&
                (entry.descriptor.expiresAtSeconds == 0L || nowSeconds <= entry.descriptor.expiresAtSeconds)
        }
        if (valid.isEmpty()) return null
        val ready = valid.filter { it.available(now) }
        val chosen = if (ready.isNotEmpty()) {
            ready.sortedWith(
                compareByDescending<BridgeHealth> { it.descriptor.weight }
                    .thenBy { it.consecutiveFailures }
                    .thenByDescending { it.lastSuccessMillis },
            ).first()
        } else {
            valid.minByOrNull { it.cooldownUntilMillis }
        }
        return chosen?.descriptor
    }

    fun recordSuccess(bridgeId: String, latencyMillis: Long? = null) {
        val now = clock.nowMillis()
        _state.update { current ->
            current.copy(
                activeBridgeId = bridgeId,
                bridges = current.bridges.map { entry ->
                    if (entry.descriptor.id == bridgeId) {
                        entry.copy(
                            consecutiveFailures = 0,
                            cooldownUntilMillis = 0L,
                            lastSuccessMillis = now,
                            lastLatencyMillis = latencyMillis,
                        )
                    } else {
                        entry
                    }
                },
            )
        }
    }

    fun recordFailure(bridgeId: String) {
        val now = clock.nowMillis()
        _state.update { current ->
            current.copy(
                activeBridgeId = current.activeBridgeId.takeUnless { it == bridgeId },
                bridges = current.bridges.map { entry ->
                    if (entry.descriptor.id == bridgeId) {
                        val failures = entry.consecutiveFailures + 1
                        val shift = (failures - 1).coerceAtMost(MAX_BACKOFF_SHIFT)
                        val backoff = (BASE_COOLDOWN_MS shl shift).coerceAtMost(MAX_COOLDOWN_MS)
                        entry.copy(consecutiveFailures = failures, cooldownUntilMillis = now + backoff)
                    } else {
                        entry
                    }
                },
            )
        }
    }

    /** Clears cooldowns on network change (e.g. Wi-Fi <-> cellular) so all bridges are retried immediately. */
    fun resetCooldowns() {
        _state.update { current ->
            current.copy(bridges = current.bridges.map { it.copy(consecutiveFailures = 0, cooldownUntilMillis = 0L) })
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val BASE_COOLDOWN_MS = 15_000L
        const val MAX_COOLDOWN_MS = 10 * 60_000L
        const val MAX_BACKOFF_SHIFT = 6
    }
}
