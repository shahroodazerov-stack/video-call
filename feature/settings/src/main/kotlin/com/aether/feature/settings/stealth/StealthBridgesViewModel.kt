package com.aether.feature.settings.stealth

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.stealth.BridgeMode
import com.aether.core.network.stealth.BridgePool
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class BridgeItemUi(
    val id: String,
    val uri: String,
    val mode: BridgeMode,
    val endpointHost: String,
    val port: Int,
    val coverSni: String,
    val isPinnedIp: Boolean,
    val isActive: Boolean,
    val inCooldown: Boolean,
    val consecutiveFailures: Int,
    val latencyMillis: Long?,
)

@Immutable
data class StealthBridgesUiState(
    val stealthEnabled: Boolean = false,
    val iranBlackoutMode: Boolean = false,
    val forceRelayCalls: Boolean = false,
    val unauthenticatedSealedSender: Boolean = true,
    val foregroundKeepalive: Boolean = false,
    val bridges: ImmutableList<BridgeItemUi> = persistentListOf(),
    val uriInput: String = "",
    val invalidUri: Boolean = false,
    val importedBridgeId: String? = null,
)

@HiltViewModel
class StealthBridgesViewModel internal constructor(
    private val pool: BridgePool,
    private val prefs: StealthPreferencesRepository,
    private val clock: Clock,
    private val onReconnect: (String) -> Unit,
) : ViewModel() {
    @Inject
    constructor(
        pool: BridgePool,
        prefs: StealthPreferencesRepository,
        relay: RelayClient,
        clock: Clock,
    ) : this(pool, prefs, clock, { reason -> relay.reconnect(reason) })

    private data class DraftState(
        val uriInput: String = "",
        val invalidUri: Boolean = false,
        val importedBridgeId: String? = null,
    )

    private val draft = MutableStateFlow(DraftState())

    val state: StateFlow<StealthBridgesUiState> = combine(pool.state, draft) { stealth, ui ->
        val now = clock.nowMillis()
        StealthBridgesUiState(
            stealthEnabled = stealth.stealthEnabled,
            iranBlackoutMode = stealth.iranBlackoutMode,
            forceRelayCalls = stealth.forceRelayCalls,
            unauthenticatedSealedSender = stealth.unauthenticatedSealedSender,
            foregroundKeepalive = stealth.foregroundKeepalive,
            bridges = stealth.bridges.map { h ->
                BridgeItemUi(
                    id = h.descriptor.id,
                    uri = h.descriptor.toUri(),
                    mode = h.descriptor.mode,
                    endpointHost = h.descriptor.endpointHost,
                    port = h.descriptor.port,
                    coverSni = h.descriptor.coverSni,
                    isPinnedIp = h.descriptor.isPinnedIp,
                    isActive = stealth.activeBridgeId == h.descriptor.id,
                    inCooldown = !h.available(now),
                    consecutiveFailures = h.consecutiveFailures,
                    latencyMillis = h.lastLatencyMillis,
                )
            }.toImmutableList(),
            uriInput = ui.uriInput,
            invalidUri = ui.invalidUri,
            importedBridgeId = ui.importedBridgeId,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), StealthBridgesUiState())

    fun onUriInputChange(value: String) {
        draft.value = draft.value.copy(uriInput = value, invalidUri = false, importedBridgeId = null)
    }

    fun setStealthEnabled(enabled: Boolean) {
        pool.setStealthEnabled(enabled)
        viewModelScope.launch {
            prefs.setStealthEnabled(enabled)
            onReconnect("stealth mode toggled")
        }
    }

    fun setIranBlackoutMode(enabled: Boolean) {
        pool.setIranBlackoutMode(enabled)
        viewModelScope.launch {
            prefs.setIranBlackoutMode(enabled)
            onReconnect("iran blackout mode toggled")
        }
    }

    fun setForegroundKeepalive(enabled: Boolean) {
        pool.setForegroundKeepalive(enabled)
        viewModelScope.launch { prefs.setForegroundKeepalive(enabled) }
    }

    fun setUnauthenticatedSealedSender(enabled: Boolean) {
        pool.setUnauthenticatedSealedSender(enabled)
        viewModelScope.launch { prefs.setUnauthenticatedSealedSender(enabled) }
    }

    fun importBridge() {
        val raw = draft.value.uriInput.trim()
        val parsed = runCatching { pool.importBridgeUri(raw) }.getOrNull()
        if (parsed == null) {
            draft.value = draft.value.copy(invalidUri = true, importedBridgeId = null)
            return
        }
        draft.value = DraftState(uriInput = "", invalidUri = false, importedBridgeId = parsed.id)
        viewModelScope.launch {
            prefs.addBridgeUri(parsed.toUri())
            if (pool.stealthEnabled) onReconnect("bridge imported")
        }
    }

    fun removeBridge(id: String, uri: String) {
        pool.removeBridge(id)
        viewModelScope.launch {
            prefs.removeBridgeUri(uri)
            if (pool.stealthEnabled) onReconnect("bridge removed")
        }
    }

    fun resetCooldowns() {
        pool.resetCooldowns()
        if (pool.stealthEnabled) onReconnect("bridge cooldowns reset")
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
