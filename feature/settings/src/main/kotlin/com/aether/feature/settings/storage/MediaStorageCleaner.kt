package com.aether.feature.settings.storage

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/** Freed space of one cleanup pass. */
data class FreedSpace(val bytes: Long, val files: Int) {
    operator fun plus(other: FreedSpace) = FreedSpace(bytes + other.bytes, files + other.files)

    companion object {
        val NONE = FreedSpace(0, 0)
    }
}

/** Only files inside the app's own storage roots may be deleted, whatever path a row claims. */
object PathGuard {
    fun isInside(path: File, roots: List<File>): Boolean {
        val canonical = runCatching { path.canonicalFile }.getOrNull() ?: return false
        return roots.any { root ->
            val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
            canonical.toPath().startsWith(rootCanonical.toPath()) && canonical != rootCanonical
        }
    }
}

/**
 * Deletes media the server can hand out again while keeping every message row: the attachment rows are first marked as not local (the
 * database stays the source of truth and the UI immediately shows "tap to download"), then the files are removed.
 */
@Singleton
class MediaStorageCleaner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val attachmentDao: AttachmentDao,
    private val dispatchers: AetherDispatchers,
    private val clock: Clock,
) {
    private val roots: List<File>
        get() = listOfNotNull(context.filesDir, context.cacheDir, context.noBackupFilesDir, context.externalCacheDir)

    /** Removes local files of at least [minSizeBytes] in each chat of [chatIds]. */
    suspend fun clean(chatIds: Collection<Ulid>, minSizeBytes: Long): FreedSpace = withContext(dispatchers.io) {
        var freed = FreedSpace.NONE
        val at = Instant.ofEpochMilli(clock.nowMillis())
        chatIds.forEach { chatId ->
            val paths = attachmentDao.clearablePathsOf(chatId, minSizeBytes)
            attachmentDao.clearLocalFiles(chatId, minSizeBytes, at)
            // A forwarded message shares its file with the original: keep what another row still shows.
            val inUse = paths.chunked(QUERY_BATCH).flatMap { attachmentDao.pathsInUse(it) }.toSet()
            freed += deleteAll((paths - inUse).map(::File))
        }
        SafeLogger.i(TAG) { "cleaned ${freed.files} files" }
        freed
    }

    /** Size of the transient cache directory (thumbnails, decoded frames, temp downloads). */
    suspend fun cacheBytes(): Long = withContext(dispatchers.io) {
        context.cacheDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    /** Empties the cache directory; it is fully regenerable. */
    suspend fun clearCache(): FreedSpace = withContext(dispatchers.io) {
        deleteAll(context.cacheDir.listFiles().orEmpty().flatMap { child -> child.walkBottomUp().toList() })
    }

    private fun deleteAll(files: List<File>): FreedSpace {
        var bytes = 0L
        var count = 0
        val allowed = roots
        files.forEach { file ->
            if (!PathGuard.isInside(file, allowed)) return@forEach
            if (file.isFile) {
                val length = file.length()
                if (file.delete()) {
                    bytes += length
                    count++
                }
            } else if (file.isDirectory) {
                file.delete()
            }
        }
        return FreedSpace(bytes, count)
    }

    private companion object {
        const val TAG = "MediaStorageCleaner"
        const val QUERY_BATCH = 400
    }
}
