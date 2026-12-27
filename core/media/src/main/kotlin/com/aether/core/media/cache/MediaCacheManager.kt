package com.aether.core.media.cache

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.media.MediaRetention
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.model.TransferState
import com.aether.core.media.autodownload.MediaSettingsRepository
import com.aether.core.media.storage.MediaWorkspace
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bytes currently used by each cache area. */
data class MediaCacheUsage(val chunkBytes: Long, val downloadBytes: Long) {
    val totalBytes: Long get() = chunkBytes + downloadBytes
}

/**
 * Phase 126 — LRU disk cache manager for received media. Evictable: the encrypted streaming chunk cache and fully
 * downloaded files (`cache/media/chunks`, `files/media/downloads`). Never evicted: unsent outgoing files, partial
 * downloads, and downloads the server no longer holds (deleting those would lose them for good).
 * Evicting a downloaded file clears the attachment's `local_path` and returns it to `REMOTE`, so the bubble falls
 * back to its ThumbHash and the user can re-download (law 2: the DB is updated before the UI sees the change).
 */
@Singleton
class MediaCacheManager @Inject constructor(
    private val workspace: MediaWorkspace,
    private val settings: MediaSettingsRepository,
    private val dao: AttachmentDao,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    private val mutex = Mutex()

    suspend fun usage(): MediaCacheUsage = withContext(dispatchers.io) {
        MediaCacheUsage(sizeOf(workspace.chunkCacheDir), sizeOf(workspace.downloadsDir))
    }

    /** Evicts least-recently-used entries until the cache fits [cap] (defaults to the user's setting). */
    suspend fun trim(cap: CacheCap? = null): Long = trimTo((cap ?: settings.current().cacheCap).bytes)

    /**
     * Removes working files nothing will read again: day-old camera, editor and share leftovers, and the oldest GIFs
     * beyond [GIF_CACHE_BYTES]. Neither has any other owner, so they would otherwise pile up for ever.
     */
    suspend fun sweep(): Long = mutex.withLock {
        withContext(dispatchers.io) {
            val cutoff = clock.nowMillis() - SCRATCH_MAX_AGE_MILLIS
            val scratch = workspace.scratchDir.listFiles().orEmpty().filter { it.isFile && it.lastModified() < cutoff }
            val inUse = scratch.map { it.absolutePath }.chunked(QUERY_BATCH).flatMap { dao.pathsInUse(it) }.toSet()
            val gifs = workspace.gifCacheDir.listFiles().orEmpty().filter { it.isFile }
                .map { CacheEntry(it.absolutePath, it.length(), it.lastModified()) }
            val victims = scratch.filter { it.absolutePath !in inUse } +
                LruEvictionPlanner.plan(gifs, GIF_CACHE_BYTES).map { File(it.path) }
            victims.sumOf { file -> file.length().takeIf { file.delete() } ?: 0L }
        }
    }

    /** "Clear media cache": drops every evictable file regardless of the cap. */
    suspend fun clearAll(): Long = trimTo(0)

    internal suspend fun trimTo(limit: Long): Long = mutex.withLock {
        withContext(dispatchers.io) {
            val entries = evictableFiles().map { CacheEntry(it.absolutePath, it.length(), it.lastModified()) }
            var freed = 0L
            // "Clear" (limit 0) is the user's own choice; an automatic trim only drops what can be fetched again.
            val evictable = if (limit == 0L) entries else entries.filter { canFetchAgain(File(it.path)) }
            val kept = entries.sumOf { it.sizeBytes } - evictable.sumOf { it.sizeBytes }
            for (victim in LruEvictionPlanner.plan(evictable, (limit - kept).coerceAtLeast(0))) {
                val file = File(victim.path)
                if (file.parentFile == workspace.downloadsDir) forgetDownload(file)
                if (file.delete()) freed += victim.sizeBytes
                file.parentFile?.takeIf { it.parentFile == workspace.chunkCacheDir && it.list().isNullOrEmpty() }?.delete()
            }
            if (freed > 0) SafeLogger.i(TAG) { "media cache trimmed by $freed bytes" }
            freed
        }
    }

    private fun evictableFiles(): List<File> {
        val chunks = workspace.chunkCacheDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }
        val downloads = workspace.downloadsDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }
        return chunks.toList() + downloads
    }

    private suspend fun canFetchAgain(file: File): Boolean {
        if (file.parentFile != workspace.downloadsDir) return true
        val id = Ulid.parseOrNull(file.name.substringBefore('.')) ?: return true
        val row = dao.get(id) ?: return true
        return MediaRetention.isReusable(row.remoteId, clock.nowMillis())
    }

    private suspend fun forgetDownload(file: File) {
        val id = runCatching { Ulid.parse(file.name.substringBefore('.')) }.getOrNull() ?: return
        val now = Instant.ofEpochMilli(clock.nowMillis())
        val row = dao.get(id) ?: return
        if (row.localPath == file.absolutePath) {
            dao.setLocalPath(id, null, now)
            dao.deleteChunks(id)
            dao.updateTransfer(id, TransferState.REMOTE, 0, now)
        }
    }

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private companion object {
        const val TAG = "MediaCache"
        const val SCRATCH_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000
        const val GIF_CACHE_BYTES = 64L * 1024 * 1024
        const val QUERY_BATCH = 400
    }
}
