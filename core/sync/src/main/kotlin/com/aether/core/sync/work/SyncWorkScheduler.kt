package com.aether.core.sync.work

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.aether.core.common.time.Clock
import com.aether.core.crypto.prekey.PreKeyReplenishWorker
import com.aether.core.database.dao.OutboxDao
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * Phase 072 — WorkManager chains for everything that must survive process death:
 *
 * - **Outbox flush**: whenever rows are pending, a unique one-shot flush (network-constrained) is armed for the
 *   earliest `next_attempt_at`; the worker re-arms it while rows remain.
 * - **Message check**: [scheduleMessageFetch] looks for new messages now and then, for phones no push reaches.
 * - **Backup**: daily, on an unmetered network while charging with a healthy battery and storage; [backupNow]
 *   chains `outbox flush → backup` so the backup includes everything just sent.
 * - **Database maintenance**: daily while idle on the charger ([DatabaseMaintenanceWorker]).
 * - **Prekeys**: the 12-hourly replenish check plus [afterRegistration], which chains `prekey upload → outbox flush`
 *   so messages queued before registration finished go out once peers can establish sessions.
 */
class SyncWorkScheduler(
    private val workManager: () -> WorkManager,
    private val outbox: OutboxDao,
    private val clock: Clock,
) {
    /** Arms the periodic jobs (idempotent; call on every app start). */
    fun schedulePeriodic() {
        PreKeyReplenishWorker.schedulePeriodic(workManager())
        val backup = PeriodicWorkRequestBuilder<BackupWorker>(BACKUP_PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(backupConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKUP_BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().enqueueUniquePeriodicWork(BACKUP_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, backup)
        val maintenance = PeriodicWorkRequestBuilder<DatabaseMaintenanceWorker>(MAINTENANCE_PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(maintenanceConstraints)
            .build()
        workManager().enqueueUniquePeriodicWork(MAINTENANCE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, maintenance)
    }

    /**
     * Checks for messages periodically: as often as Android allows where nothing else can wake this phone, and rarely
     * where push does, for the pushes that get lost ([pushAvailable]).
     */
    fun scheduleMessageFetch(pushAvailable: Boolean) {
        val period = if (pushAvailable) FETCH_PERIOD_WITH_PUSH_MINUTES else FETCH_PERIOD_MINUTES
        val fetch = PeriodicWorkRequestBuilder<MessageFetchWorker>(period, TimeUnit.MINUTES)
            .setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.LINEAR, ACTIVE_FETCH_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        workManager().enqueueUniquePeriodicWork(MESSAGE_FETCH, ExistingPeriodicWorkPolicy.UPDATE, fetch)
    }

    /** Keeps a flush armed while the outbox has pending rows. */
    fun watchOutbox(scope: CoroutineScope): Job = scope.launch {
        outbox.observePendingCount().distinctUntilChanged().filter { it > 0 }.collect { rearmOutboxFlush() }
    }

    /** Schedules the next flush for the earliest retry time (or cancels it when nothing is pending). */
    suspend fun rearmOutboxFlush() {
        val next = outbox.nextAttemptAt() ?: return
        val delay = (next.toEpochMilli() - clock.nowMillis()).coerceAtLeast(0L)
        workManager().enqueueUniqueWork(OUTBOX_FLUSH, ExistingWorkPolicy.REPLACE, flushRequest(delay))
    }

    /** Uploads prekeys, then flushes whatever was queued while unregistered. */
    fun afterRegistration() {
        val prekeys = OneTimeWorkRequestBuilder<PreKeyReplenishWorker>()
            .setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, PREKEY_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        workManager().beginUniqueWork(REGISTRATION_CHAIN, ExistingWorkPolicy.REPLACE, prekeys)
            .then(flushRequest(0L))
            .enqueue()
    }

    /** User-requested backup: flush first so just-sent messages are in it. */
    fun backupNow() {
        val backup = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(backupConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKUP_BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().beginUniqueWork(BACKUP_CHAIN, ExistingWorkPolicy.KEEP, flushRequest(0L))
            .then(backup)
            .enqueue()
    }

    private fun flushRequest(delayMillis: Long): OneTimeWorkRequest = OneTimeWorkRequestBuilder<OutboxFlushWorker>()
        .setConstraints(connected)
        .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
        .apply { if (delayMillis == 0L) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, FLUSH_BACKOFF_SECONDS, TimeUnit.SECONDS)
        .addTag(OUTBOX_FLUSH)
        .build()

    companion object {
        const val OUTBOX_FLUSH = "aether.outbox.flush"
        const val MESSAGE_FETCH = "aether.messages.fetch"
        private const val ACTIVE_FETCH_BACKOFF_SECONDS = 120L
        const val FETCH_PERIOD_MINUTES = 15L
        const val FETCH_PERIOD_WITH_PUSH_MINUTES = 240L
        const val BACKUP_PERIODIC = "aether.backup.periodic"
        const val MAINTENANCE_PERIODIC = "aether.database.maintenance"
        const val BACKUP_CHAIN = "aether.backup.now"
        const val REGISTRATION_CHAIN = "aether.registration.chain"
        private const val BACKUP_PERIOD_HOURS = 24L
        private const val MAINTENANCE_PERIOD_HOURS = 24L
        private const val BACKUP_BACKOFF_MINUTES = 15L
        private const val PREKEY_BACKOFF_SECONDS = 10L
        private const val FLUSH_BACKOFF_SECONDS = 30L

        private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Rewriting the database is disk- and CPU-heavy: only while the phone is idle on the charger. */
        val maintenanceConstraints: Constraints = Constraints.Builder()
            .setRequiresDeviceIdle(true)
            .setRequiresCharging(true)
            .setRequiresStorageNotLow(true)
            .build()

        val backupConstraints: Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
    }
}
