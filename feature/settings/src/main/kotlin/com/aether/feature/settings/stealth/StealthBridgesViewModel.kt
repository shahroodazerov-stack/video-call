package com.aether.feature.settings.stealth

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.database.prefs.EcoMode
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.stealth.BridgeMode
import com.aether.core.network.stealth.BridgePool
import com.aether.core.sync.mesh.OfflineAiPackCatalog
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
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
data class OfflinePackItemUi(
    val id: String,
    val title: String,
    val categoryLabel: String,
    val sizeMb: Float,
)

@Immutable
data class StealthBridgesUiState(
    val stealthEnabled: Boolean = true,
    val iranBlackoutMode: Boolean = true,
    val forceRelayCalls: Boolean = true,
    val unauthenticatedSealedSender: Boolean = true,
    val foregroundKeepalive: Boolean = true,
    val constantCadenceCover: Boolean = true,
    val autoPlaySemanticTts: Boolean = false,
    val preferTalkingHeadVideo: Boolean = true,
    val ecoMode: EcoMode = EcoMode.AUTO,
    val bridges: ImmutableList<BridgeItemUi> = persistentListOf(),
    val offlinePacks: ImmutableList<OfflinePackItemUi> = defaultPackItems(),
    val uriInput: String = "",
    val invalidUri: Boolean = false,
    val importedBridgeId: String? = null,
) {
    companion object {
        fun defaultPackItems(): ImmutableList<OfflinePackItemUi> = OfflineAiPackCatalog.packs.map { spec ->
            OfflinePackItemUi(
                id = spec.id,
                title = spec.title,
                categoryLabel = spec.kind.label,
                sizeMb = spec.expectedBytes.toFloat() / (1024f * 1024f),
            )
        }.toImmutableList()
    }
}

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

    val state: StateFlow<StealthBridgesUiState> = combine(
        pool.state,
        prefs.preferences.onStart { emit(StealthPreferencesRepository.DEFAULT) },
        draft,
    ) { stealth, stored, ui ->
        val now = clock.nowMillis()
        StealthBridgesUiState(
            stealthEnabled = stored.stealthEnabled,
            iranBlackoutMode = stored.iranBlackoutMode,
            forceRelayCalls = stealth.forceRelayCalls || stored.stealthEnabled || stored.iranBlackoutMode,
            unauthenticatedSealedSender = stored.unauthenticatedSealedSender,
            foregroundKeepalive = stored.foregroundKeepalive,
            constantCadenceCover = stored.constantCadenceCover,
            autoPlaySemanticTts = stored.autoPlaySemanticTts,
            preferTalkingHeadVideo = stored.preferTalkingHeadVideo,
            ecoMode = stored.ecoMode,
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
            offlinePacks = StealthBridgesUiState.defaultPackItems(),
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

    fun setConstantCadenceCover(enabled: Boolean) {
        viewModelScope.launch { prefs.setConstantCadenceCover(enabled) }
    }

    fun setAutoPlaySemanticTts(enabled: Boolean) {
        viewModelScope.launch { prefs.setAutoPlaySemanticTts(enabled) }
    }

    fun setPreferTalkingHeadVideo(enabled: Boolean) {
        viewModelScope.launch { prefs.setPreferTalkingHeadVideo(enabled) }
    }

    fun setEcoMode(mode: EcoMode) {
        viewModelScope.launch { prefs.setEcoMode(mode) }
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
