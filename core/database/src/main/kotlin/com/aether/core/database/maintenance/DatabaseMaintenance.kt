package com.aether.core.database.maintenance

import android.database.SQLException
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.AetherDatabase
import com.aether.core.database.search.MessageSearchEngine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Housekeeping for the encrypted message database, run from an idle-and-charging worker:
 *
 * - merges the full-text index segments and verifies the index against `messages` (repairing it on a mismatch);
 * - `PRAGMA optimize`, so the query planner's statistics follow the data;
 * - gives free pages back to the file system with `VACUUM` once they are at least a quarter of the file and
 *   [MIN_RECLAIM_BYTES]. SQLite never shrinks the file on its own, so without this a phone that deleted chats or
 *   used disappearing messages keeps the space of every message it ever held. `VACUUM` rewrites the whole file,
 *   so it needs about twice the database size free on disk, and is skipped otherwise.
 *
 * The full-text indexes are keyed by `messages.local_id`, an `INTEGER PRIMARY KEY` that `VACUUM` never renumbers.
 */
@Singleton
class DatabaseMaintenance @Inject constructor(
    private val database: AetherDatabase,
    private val search: MessageSearchEngine,
) {
    /** What one run did. */
    data class Report(
        val indexConsistent: Boolean,
        val sizeBytes: Long,
        val freeBytes: Long,
        val vacuumed: Boolean,
    )

    /** Runs every step; blocking SQL, call off the main thread. [diskFreeBytes] is the space left on the volume. */
    suspend fun run(diskFreeBytes: Long): Report {
        search.optimize()
        val consistent = search.verifyOrRepair()
        val db = database.openHelper.writableDatabase
        db.query("PRAGMA optimize").use { it.moveToFirst() }
        val page = db.pragma("page_size")
        val size = db.pragma("page_count") * page
        val free = db.pragma("freelist_count") * page
        val vacuumed = shouldVacuum(size, free, diskFreeBytes) && vacuum(db)
        return Report(consistent, size, free, vacuumed)
    }

    private fun vacuum(db: SupportSQLiteDatabase): Boolean = try {
        db.execSQL("VACUUM")
        true
    } catch (e: SQLException) {
        // Busy (a reader holds the database) or out of space: the next run tries again.
        SafeLogger.w(TAG, e) { "vacuum skipped" }
        false
    }

    private fun SupportSQLiteDatabase.pragma(name: String): Long = query("PRAGMA $name").use { c ->
        if (c.moveToFirst()) c.getLong(0) else 0L
    }

    companion object {
        private const val TAG = "DbMaintenance"

        /** Below this, rewriting the file is not worth the flash wear. */
        const val MIN_RECLAIM_BYTES = 8L * 1024 * 1024

        /** Free pages must be at least 1/[FREE_FRACTION_DIVISOR] of the file. */
        private const val FREE_FRACTION_DIVISOR = 4

        /** `VACUUM` writes a full copy (and its journal) before replacing the file. */
        private const val DISK_HEADROOM_FACTOR = 2

        fun shouldVacuum(sizeBytes: Long, freeBytes: Long, diskFreeBytes: Long): Boolean =
            freeBytes >= MIN_RECLAIM_BYTES &&
                freeBytes * FREE_FRACTION_DIVISOR >= sizeBytes &&
                diskFreeBytes >= sizeBytes * DISK_HEADROOM_FACTOR
    }
}
