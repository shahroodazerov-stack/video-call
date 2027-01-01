package com.aether.core.media.transfer.upload

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Runs [ResumableMediaUploader] for one attachment under WorkManager, so uploads survive process death, reboots and
 * 2G drops: every retry resumes from the exact last acknowledged chunk recorded in Room. Network failures retry with
 * linear backoff (30 s per attempt, WorkManager cap); permanent failures end the work and leave the row `FAILED`.
 */
@HiltWorker
class MediaUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val uploader: ResumableMediaUploader,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ATTACHMENT_ID)?.let { runCatching { Ulid.parse(it) }.getOrNull() } ?: return Result.failure()
        return try {
            val result = withUploadDeferral {
                uploader.upload(id) { sent, total -> setProgressAsync(workDataOf(KEY_SENT to sent, KEY_TOTAL to total)) }
            }
            Result.success(workDataOf(KEY_MEDIA_ID to result.mediaId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: MediaUploadException) {
            if (e.permanent) {
                SafeLogger.e(TAG, e) { "upload failed permanently" }
                Result.failure()
            } else {
                SafeLogger.w(TAG, e) { "upload interrupted, attempt=$runAttemptCount; will resume" }
                Result.retry()
            }
        } catch (e: java.io.IOException) {
            SafeLogger.w(TAG, e) { "upload I/O failure, attempt=$runAttemptCount" }
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "MediaUploadWorker"
        const val KEY_ATTACHMENT_ID = "attachment_id"
        const val KEY_SENT = "sent"
        const val KEY_TOTAL = "total"
        const val KEY_MEDIA_ID = "media_id"

        fun uniqueName(attachmentId: Ulid) = "aether.media.upload.$attachmentId"
    }
}

/** Enqueues/cancels upload work; unique per attachment so a double tap never uploads twice. */
@Singleton
class MediaUploadScheduler @Inject constructor(@ApplicationContext private val context: Context) {
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    fun enqueue(attachmentId: Ulid, unmeteredOnly: Boolean = false) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<MediaUploadWorker>()
            .setInputData(workDataOf(MediaUploadWorker.KEY_ATTACHMENT_ID to attachmentId.toString()))
            .setConstraints(constraints)
            // Policy deferrals share this counter with network errors. Keep increasing the delay
            // without turning a few yields to interactive traffic into hours of inactivity.
            .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG_UPLOAD)
            .build()
        workManager.enqueueUniqueWork(MediaUploadWorker.uniqueName(attachmentId), ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(attachmentId: Ulid) {
        workManager.cancelUniqueWork(MediaUploadWorker.uniqueName(attachmentId))
    }

    companion object {
        const val TAG_UPLOAD = "aether.media.upload"
        private const val BACKOFF_SECONDS = 30L
    }
}

// WorkManager counts a policy deferral as another failed attempt. Recheck local
// eligibility for a bounded period before incurring another growing backoff.
// Never retry network I/O, permanent failures or an interrupted transfer here.
internal suspend fun <T> withUploadDeferral(
    pause: suspend (Long) -> Unit = { delay(it) },
    transfer: suspend () -> T,
): T {
    repeat(LOCAL_RECHECKS) {
        try {
            return transfer()
        } catch (error: MediaUploadException) {
            if (error.permanent || !error.waitingBeforeTransfer) throw error
            SafeLogger.i("MediaUploadWorker") { "upload ${error.message}; looking again shortly" }
            pause(LOCAL_RECHECK_MS)
        }
    }
    return transfer()
}

private const val LOCAL_RECHECKS = 4
private const val LOCAL_RECHECK_MS = 30_000L
