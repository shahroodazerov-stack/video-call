package com.aether.core.sync.history

import android.database.SQLException
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.database.AetherDatabase
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.sync.groups.GroupAvatarStore
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Progress of the history transfer on this device, for the UI. */
sealed interface HistoryTransferState {
    data object Idle : HistoryTransferState

    data class Sending(val chunks: Int, val overLan: Boolean?) : HistoryTransferState

    data class Receiving(val done: Int, val total: Int, val overLan: Boolean) : HistoryTransferState

    data class Finished(val messages: Int, val overLan: Boolean) : HistoryTransferState

    data object Failed : HistoryTransferState
}

/** How long each side waits; shortened in tests. */
class HistoryTiming(
    /** The companion polls for the manifest every [pollMillis] and then connects, so one on the same Wi-Fi is there well within this. */
    val lanGraceMillis: Long = 15_000,
    val lanConnectMillis: Int = 1_500,
    val pollMillis: Long = 2_000,
    /** A companion that fetches nothing for this long has left the LAN. */
    val lanStallMillis: Long = 30_000,
    val manifestTimeoutMillis: Long = 15 * 60_000L,
    val chunkTimeoutMillis: Long = 10 * 60_000L,
)

/**
 * Phase 165 — device-to-device encrypted history transfer when a companion links. The primary exports the last 90
 * days of chats and messages (Vault, view-once, revoked and disappearing content never leave it), seals each chunk
 * ([HistoryCodec]) and publishes a sealed manifest at the gateway. A companion on the same Wi-Fi fetches the chunks
 * straight from the primary over the LAN; otherwise the primary uploads the compressed chunks to the account-scoped
 * relay after a grace period and the companion downloads them from there. The transfer id is the linking session's
 * provisioning id, which both devices know.
 */
class HistoryTransferService(
    private val store: HistoryStoreHandle,
    private val identities: IdentityStore,
    private val relay: HistoryRelay,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val random: SecureRandom,
    private val timing: HistoryTiming = HistoryTiming(),
    private val lanEndpoints: (port: Int) -> List<String> = LanHistoryServer::localEndpoints,
    /** Waits for the approved companion. The export is made after it, so no message falls between history and sync. */
    private val awaitCompanion: suspend () -> Boolean = { true },
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val _state = MutableStateFlow<HistoryTransferState>(HistoryTransferState.Idle)
    val state: StateFlow<HistoryTransferState> = _state.asStateFlow()

    /** Primary, right after approving a companion: runs in the background and survives the linking screen. */
    fun startSending(transferId: ByteArray): Job = scope.launch { guarded { send(transferId) } }

    /** Companion, right after registering. */
    fun startReceiving(transferId: ByteArray): Job = scope.launch { guarded { receive(transferId) } }

    suspend fun send(transferId: ByteArray) = withContext(dispatchers.io) {
        if (!awaitCompanion()) throw IOException("the companion never joined")
        val batches = store.value.export(Instant.ofEpochMilli(clock.nowMillis()))
        HistoryCodec(identities.getIdentityKeyPair(), transferId, random).use { codec ->
            val chunks = batches.mapIndexed { i, batch -> codec.seal(i, batch, HistoryBatch.serializer()) }
            LanHistoryServer(transferId, chunks).use { lan ->
                lan.start()
                val manifest = HistoryManifest(chunks.size, lanEndpoints(lan.port), clock.nowMillis())
                relay.put(transferId, HistoryCodec.MANIFEST, codec.seal(HistoryCodec.MANIFEST, manifest, HistoryManifest.serializer()))
                _state.value = HistoryTransferState.Sending(chunks.size, overLan = null)
                val companionOnLan = withTimeoutOrNull(timing.lanGraceMillis) {
                    while (!lan.connected) delay(timing.pollMillis.coerceAtMost(LAN_POLL_MS))
                    true
                } == true
                if (companionOnLan) {
                    _state.value = HistoryTransferState.Sending(chunks.size, overLan = true)
                }
                val overLan = companionOnLan && servedOverLan(lan)
                if (!overLan) {
                    // Never there, or gone half way: the companion carries on from the relay.
                    _state.value = HistoryTransferState.Sending(chunks.size, overLan = false)
                    chunks.forEachIndexed { i, chunk -> relay.put(transferId, i, chunk) }
                }
                SafeLogger.i(TAG) { "history sent: ${chunks.size} chunks, lan=$overLan" }
                _state.value = HistoryTransferState.Finished(batches.sumOf { it.messages.size }, overLan)
            }
        }
    }

    /** Waits while the companion keeps fetching; false when it stopped before it had everything. */
    private suspend fun servedOverLan(lan: LanHistoryServer): Boolean {
        var served = -1
        while (!lan.complete && lan.served > served) {
            served = lan.served
            withTimeoutOrNull(timing.lanStallMillis) { while (!lan.complete) delay(LAN_POLL_MS) }
        }
        return lan.complete
    }

    /** Returns the number of messages imported. */
    suspend fun receive(transferId: ByteArray): Int = withContext(dispatchers.io) {
        HistoryCodec(identities.getIdentityKeyPair(), transferId, random).use { codec ->
            val sealedManifest = withTimeoutOrNull(timing.manifestTimeoutMillis) { poll { relay.get(transferId, HistoryCodec.MANIFEST) } }
                ?: throw IOException("the primary never published the history manifest")
            val manifest = codec.open(HistoryCodec.MANIFEST, sealedManifest, HistoryManifest.serializer())
            val lan = LanHistoryClient.connect(manifest.lanEndpoints, transferId, timing.lanConnectMillis)
            var imported = 0
            val chatIds = HashMap<Ulid, Ulid>()
            var overLan = lan != null
            lan.use { client ->
                for (i in 0 until manifest.chunks) {
                    val direct = if (overLan) client?.fetchOrNull(i) else null
                    if (direct == null) overLan = false
                    val sealed = direct
                        ?: withTimeoutOrNull(timing.chunkTimeoutMillis) { poll { relay.get(transferId, i) } }
                        ?: throw IOException("history chunk $i never arrived")
                    val batch = codec.open(i, sealed, HistoryBatch.serializer())
                    imported += store.value.import(batch, Instant.ofEpochMilli(clock.nowMillis()), chatIds)
                    _state.value = HistoryTransferState.Receiving(i + 1, manifest.chunks, overLan)
                }
            }
            if (!overLan) relay.delete(transferId)
            SafeLogger.i(TAG) { "history received: $imported messages, lan=$overLan" }
            _state.value = HistoryTransferState.Finished(imported, overLan)
            imported
        }
    }

    private suspend fun poll(fetch: suspend () -> ByteArray?): ByteArray {
        while (true) {
            fetch()?.let { return it }
            delay(timing.pollMillis)
        }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "history transfer failed" }
            _state.value = HistoryTransferState.Failed
        } catch (e: CryptoException) {
            SafeLogger.w(TAG, e) { "history transfer rejected" }
            _state.value = HistoryTransferState.Failed
        } catch (e: SQLException) {
            SafeLogger.e(TAG, e) { "history could not be stored" }
            _state.value = HistoryTransferState.Failed
        }
    }

    private companion object {
        const val TAG = "HistoryTransfer"
        const val LAN_POLL_MS = 100L
    }
}

/** Indirection so the store (internal) can be constructed by DI and tests in this module. */
class HistoryStoreHandle internal constructor(internal val value: HistoryStore) {
    companion object {
        fun of(database: AetherDatabase, avatars: GroupAvatarStore, transaction: DatabaseTransactionRunner) =
            HistoryStoreHandle(HistoryStore(database, avatars, transaction))
    }
}
