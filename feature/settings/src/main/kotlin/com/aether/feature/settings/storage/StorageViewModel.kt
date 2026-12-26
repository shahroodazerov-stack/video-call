package com.aether.feature.settings.storage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.BandwidthDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.media.autodownload.AutoDownloadCategory
import com.aether.core.media.autodownload.AutoDownloadNetwork
import com.aether.core.media.autodownload.MediaSettingsRepository
import com.aether.feature.settings.ui.displayTitle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Transient, non-persisted screen state (operation progress, period choice, cache size snapshot). */
private data class StorageLocalState(
    val period: SavingsPeriod = SavingsPeriod.Month,
    val cacheBytes: Long = 0,
    val running: StorageOperation? = null,
    val lastResult: CleanupResult? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StorageViewModel @Inject constructor(
    private val cleaner: MediaStorageCleaner,
    private val clock: Clock,
    private val mediaSettings: MediaSettingsRepository,
    attachmentDao: AttachmentDao,
    bandwidthDao: BandwidthDao,
    chatDao: ChatDao,
) : ViewModel() {
    private val local = MutableStateFlow(StorageLocalState())

    private val titles = combine(
        chatDao.observeChatList(archived = false, includeLocked = false),
        chatDao.observeChatList(archived = true, includeLocked = false),
    ) { active, archived -> (active + archived).associate { it.chat.id.value to it.displayTitle() } }

    private val chats = combine(attachmentDao.observeStorageByChat(), titles) { usage, names ->
        usage.map { ChatStorageUi(it.chatId.value, names[it.chatId.value], it.bytes, it.files) }
    }

    private val savings = local.map { it.period }.distinctUntilChanged().flatMapLatest { period ->
        bandwidthDao.observeTotalsByCategory(StorageMath.fromDay(clock.nowMillis(), period)).map(StorageMath::savings)
    }

    val state: StateFlow<StorageUiState> = combine(chats, savings, local, mediaSettings.settings) { chats, savings, local, media ->
        StorageUiState(
            autoDownload = media.matrix,
            loading = false,
            totalMediaBytes = chats.sumOf { it.bytes },
            totalFiles = chats.sumOf { it.files },
            cacheBytes = local.cacheBytes,
            chats = chats.toImmutableList(),
            slices = StorageMath.slices(chats),
            period = local.period,
            savings = savings,
            running = local.running,
            lastResult = local.lastResult,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), StorageUiState())

    init {
        refreshCache()
    }

    fun setPeriod(period: SavingsPeriod) = local.update { it.copy(period = period) }

    fun setAutoDownload(network: AutoDownloadNetwork, category: AutoDownloadCategory, enabled: Boolean) {
        viewModelScope.launch { mediaSettings.setAutoDownload(network, category, enabled) }
    }

    fun dismissResult() = local.update { it.copy(lastResult = null) }

    /** "Clean files > 5 MB" across every chat. */
    fun cleanLargeFiles() = runOperation(StorageOperation.CleanLargeFiles) {
        cleaner.clean(allChatIds(), StorageMath.LARGE_FILE_BYTES)
    }

    /** "Clear media cache, keep text": every downloaded file plus the transient cache; messages stay. */
    fun clearMediaCache() = runOperation(StorageOperation.ClearMediaCache) {
        cleaner.clean(allChatIds(), minSizeBytes = 0) + cleaner.clearCache()
    }

    fun clearChat(chatId: String) = runOperation(StorageOperation.ClearChat) {
        val id = Ulid.parseOrNull(chatId)
        if (id == null) FreedSpace.NONE else cleaner.clean(listOf(id), minSizeBytes = 0)
    }

    private fun allChatIds(): List<Ulid> = state.value.chats.mapNotNull { Ulid.parseOrNull(it.chatId) }

    private fun runOperation(operation: StorageOperation, block: suspend () -> FreedSpace) {
        if (local.value.running != null) return
        local.update { it.copy(running = operation, lastResult = null) }
        viewModelScope.launch {
            val outcome = runCatching { block() }
            outcome.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
                SafeLogger.w(TAG, error) { "storage cleanup failed: ${operation.name}" }
            }
            val freed = outcome.getOrNull()
            val result = CleanupResult(operation, freed?.bytes ?: 0, freed?.files ?: 0, succeeded = freed != null)
            local.update { it.copy(running = null, lastResult = result) }
            refreshCache()
        }
    }

    private fun refreshCache() {
        viewModelScope.launch {
            val bytes = cleaner.cacheBytes()
            local.update { it.copy(cacheBytes = bytes) }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
        const val TAG = "StorageViewModel"
    }
}
