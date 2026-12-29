package com.aether.core.sync.work

import android.content.Context
import android.database.SQLException
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupQuotaExceededException
import com.aether.core.database.maintenance.DatabaseMaintenance
import com.aether.core.network.relay.RelayClient
import com.aether.core.sync.backup.BackupKeySource
import com.aether.core.sync.engine.BackgroundCatchUp
import com.aether.core.sync.outbox.OutboxProcessor
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Phase 072 — drains the outbox in the background (process restarted by WorkManager, app swiped away, Doze
 * maintenance window). Rows that still wait for a backoff re-arm the next flush via [SyncWorkScheduler].
 */
@HiltWorker
class OutboxFlushWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val outbox: OutboxProcessor,
    private val scheduler: SyncWorkScheduler,
    private val catchUp: BackgroundCatchUp,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // The process may have been started for this: without a connection nothing would be sent.
        if (!catchUp.awaitLink(MAX_LINK_WAIT_MS)) return Result.retry()
        val sent = withTimeoutOrNull(MAX_RUN_MS) { outbox.drain() }
        SafeLogger.d(TAG) { "outbox flush sent=${sent ?: "timeout"}" }
        scheduler.rearmOutboxFlush()
        return Result.success()
    }

    companion object {
        private const val TAG = "OutboxFlushWorker"

        /** Well under WorkManager's 10-minute execution limit. */
        const val MAX_RUN_MS = 8 * 60_000L
        const val MAX_LINK_WAIT_MS = 60_000L
    }
}

/** Looks for new messages without a push having announced them ([SyncWorkScheduler.scheduleMessageFetch]). */
@HiltWorker
class MessageFetchWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val relay: RelayClient,
    private val catchUp: BackgroundCatchUp,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (runAttemptCount == 0 && relay.deferPeriodicFetch()) return Result.retry()
        val done = catchUp.run(MAX_RUN_MS)
        SafeLogger.d(TAG) { "message check, up to date=$done" }
        return Result.success()
    }

    companion object {
        private const val TAG = "MessageFetchWorker"
        const val MAX_RUN_MS = 60_000L
    }
}

/** Phase 072 — encrypted, deduplicated backup on an unmetered network while charging. */
@HiltWorker
class BackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: BackupEngine,
    private val keys: BackupKeySource,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val backupKeys = keys.keys() ?: return Result.success()
        return try {
            val result = engine.createBackup(backupKeys, keys.nextSequence())
            keys.onBackupCompleted(result)
            SafeLogger.i(TAG) { "backup ${result.sequence}: ${result.uploadedChunks} new, ${result.reusedChunks} reused chunks" }
            Result.success()
        } catch (e: BackupQuotaExceededException) {
            // Even the newest generation alone does not fit: retrying now cannot help; the next period tries again.
            SafeLogger.w(TAG, e) { "backup does not fit the account's quota" }
            Result.failure()
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "backup interrupted, attempt=$runAttemptCount" }
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "BackupWorker"
        const val MAX_ATTEMPTS = 5
    }
}

/** Database housekeeping (index merge and check, planner statistics, space reclaim) while idle and charging. */
@HiltWorker
class DatabaseMaintenanceWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val maintenance: DatabaseMaintenance,
    private val dispatchers: AetherDispatchers,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(dispatchers.io) {
        try {
            val report = maintenance.run(diskFreeBytes = applicationContext.filesDir.usableSpace)
            SafeLogger.i(TAG) {
                "maintenance: index ok=${report.indexConsistent}, ${report.freeBytes} of ${report.sizeBytes} B free, " +
                    "vacuumed=${report.vacuumed}"
            }
            Result.success()
        } catch (e: SQLException) {
            SafeLogger.w(TAG, e) { "maintenance failed" }
            Result.failure()
        }
    }

    companion object {
        private const val TAG = "DbMaintenanceWorker"
    }
}
