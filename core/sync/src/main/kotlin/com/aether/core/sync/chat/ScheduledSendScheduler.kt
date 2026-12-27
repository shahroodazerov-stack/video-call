package com.aether.core.sync.chat

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.MessageDao
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withContext

/** Arms a WorkManager wake-up at the next due time of some timed local job. */
fun interface WorkTimer {
    fun armAt(uniqueName: String, delayMillis: Long, request: (Long) -> OneTimeWorkRequest)
}

/** WorkManager-backed [WorkTimer]: one unique REPLACE request per job name. */
class WorkManagerTimer(private val workManager: () -> WorkManager) : WorkTimer {
    override fun armAt(uniqueName: String, delayMillis: Long, request: (Long) -> OneTimeWorkRequest) {
        workManager().enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request(delayMillis.coerceAtLeast(0L)))
    }
}

/**
 * Phase 104 — local Scheduled Send queue. Scheduled messages are stored (status SCHEDULED, hidden from the timeline)
 * without an outbox row, so reconnect "expedite" can never fire them early. At the due time [ScheduledSendWorker]
 * moves each into the timeline (re-stamped) and only then seals and queues it.
 */
class ScheduledSendScheduler(
    private val messages: MessageDao,
    private val dispatcher: MessageDispatcher,
    private val timer: WorkTimer,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val transaction: DatabaseTransactionRunner,
) {
    /** Re-arms the worker for the earliest scheduled message (call after every schedule change and on app start). */
    suspend fun rearm() {
        val next = withContext(dispatchers.io) { messages.nextScheduledAt() } ?: return
        timer.armAt(WORK_NAME, next.toEpochMilli() - clock.nowMillis()) { delay ->
            OneTimeWorkRequestBuilder<ScheduledSendWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS).addTag(WORK_NAME).build()
        }
    }

    /** Releases every due message; returns how many were queued. */
    suspend fun releaseDue(): Int {
        val now = Instant.ofEpochMilli(clock.nowMillis())
        val due = withContext(dispatchers.io) { messages.dueScheduled(now) }
        val released = due.count { release(it.id) }
        rearm()
        return released
    }

    /** "Send now" from the tray, or the due-time release. */
    suspend fun release(id: Ulid): Boolean {
        val now = Instant.ofEpochMilli(clock.nowMillis())
        // One transaction: a message that left the schedule without an outbox row would never be sent.
        return withContext(dispatchers.io) {
            transaction {
                val moved = messages.releaseScheduled(id, now)
                if (moved) dispatcher.dispatch(id)
                moved
            }
        }
    }

    companion object {
        const val WORK_NAME = "aether.chat.scheduled-send"
    }
}

/** Fires at the earliest scheduled-send time (Phase 104). */
@HiltWorker
class ScheduledSendWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val scheduler: ScheduledSendScheduler,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val released = scheduler.releaseDue()
        SafeLogger.d(TAG) { "released $released scheduled messages" }
        return Result.success()
    }

    private companion object {
        const val TAG = "ScheduledSend"
    }
}
