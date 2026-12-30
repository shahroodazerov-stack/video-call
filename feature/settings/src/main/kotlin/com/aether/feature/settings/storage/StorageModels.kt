package com.aether.feature.settings.storage

import androidx.compose.runtime.Immutable
import com.aether.core.database.model.BandwidthCategory
import com.aether.core.database.relation.BandwidthCategoryTotal
import com.aether.core.media.autodownload.AutoDownloadMatrix
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Codec family credited with the savings of a bandwidth category. */
enum class SavingsCodec {
    /** Zstd-compressed message envelopes, sync and backup frames. */
    Zstd,

    /** ThumbHash micro-previews sent instead of eager full media downloads. */
    ThumbHash,

    /** Opus-encoded call audio. */
    Opus,
    ;

    companion object {
        fun of(category: BandwidthCategory): SavingsCodec? = when (category) {
            BandwidthCategory.MESSAGES, BandwidthCategory.SYNC, BandwidthCategory.BACKUP -> Zstd
            BandwidthCategory.MEDIA, BandwidthCategory.STORIES -> ThumbHash
            BandwidthCategory.VOICE_CALLS, BandwidthCategory.VIDEO_CALLS -> Opus
            BandwidthCategory.UNKNOWN -> null
        }
    }
}

/** How far back the savings card looks. */
enum class SavingsPeriod(val days: Long) {
    Week(7),
    Month(30),
    Year(365),
}

@Immutable
data class ChatStorageUi(val chatId: String, val title: String?, val bytes: Long, val files: Int)

@Immutable
data class SavingsUi(val codec: SavingsCodec, val rawBytes: Long, val wireBytes: Long) {
    val savedBytes: Long get() = (rawBytes - wireBytes).coerceAtLeast(0)

    /** Fraction of the raw size that never hit the network, 0..1. */
    val ratio: Float get() = if (rawBytes <= 0) 0f else savedBytes.toFloat() / rawBytes
}

/** One bubble of the storage raft; [chatId] `null` stands for all the other chats together. */
@Immutable
data class StorageSlice(val chatId: String?, val bytes: Long, val fraction: Float)

/** Work currently running, so buttons can show progress and refuse double taps. */
enum class StorageOperation { CleanLargeFiles, ClearMediaCache, ClearChat }

/** Outcome of the last cleanup, shown as a confirmation line. */
@Immutable
data class CleanupResult(val operation: StorageOperation, val freedBytes: Long, val files: Int, val succeeded: Boolean = true)

@Immutable
data class StorageUiState(
    val autoDownload: AutoDownloadMatrix = AutoDownloadMatrix.DEFAULT,
    val loading: Boolean = true,
    val totalMediaBytes: Long = 0,
    val totalFiles: Int = 0,
    val cacheBytes: Long = 0,
    val chats: ImmutableList<ChatStorageUi> = persistentListOf(),
    val slices: ImmutableList<StorageSlice> = persistentListOf(),
    val period: SavingsPeriod = SavingsPeriod.Month,
    val savings: ImmutableList<SavingsUi> = persistentListOf(),
    val running: StorageOperation? = null,
    val lastResult: CleanupResult? = null,
) {
    val totalSavedBytes: Long get() = savings.sumOf { it.savedBytes }
}

/** Pure aggregation helpers for the dashboard (unit-tested without Android). */
object StorageMath {
    const val LARGE_FILE_BYTES = 5L * 1024 * 1024
    const val MAX_SLICES = 5

    /** Largest [MAX_SLICES] chats one by one, the rest folded into one with a `null` id. */
    fun slices(chats: List<ChatStorageUi>): ImmutableList<StorageSlice> {
        val total = chats.sumOf { it.bytes }
        if (total <= 0) return persistentListOf()
        val sorted = chats.sortedByDescending { it.bytes }
        val head = sorted.take(MAX_SLICES).map { StorageSlice(it.chatId, it.bytes, it.bytes.toFloat() / total) }
        val restBytes = sorted.drop(MAX_SLICES).sumOf { it.bytes }
        val rest = if (restBytes > 0) listOf(StorageSlice(null, restBytes, restBytes.toFloat() / total)) else emptyList()
        return (head + rest).toImmutableList()
    }

    /** Groups category totals by codec, always listing every codec in declaration order. */
    fun savings(totals: List<BandwidthCategoryTotal>): ImmutableList<SavingsUi> {
        val grouped = totals.groupBy { SavingsCodec.of(it.category) }
        return SavingsCodec.entries.map { codec ->
            val rows = grouped[codec].orEmpty()
            SavingsUi(codec, rawBytes = rows.sumOf { it.bytesRaw }, wireBytes = rows.sumOf { it.bytesWire })
        }.toImmutableList()
    }

    /** First epoch day included in [period] counting today. */
    fun fromDay(nowMillis: Long, period: SavingsPeriod): Long = Math.floorDiv(nowMillis, MILLIS_PER_DAY) - (period.days - 1)

    private const val MILLIS_PER_DAY = 86_400_000L
}
