package com.aether.core.media.transfer.download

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
import com.aether.core.media.cache.MediaCacheManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** Background full download (auto-download or tap-to-download) that resumes chunk-exactly after interruptions. */
@HiltWorker
class MediaDownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val downloader: ResumableMediaDownloader,
    private val cache: MediaCacheManager,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ATTACHMENT_ID)?.let { runCatching { Ulid.parse(it) }.getOrNull() } ?: return Result.failure()
        return try {
            downloader.download(id) { done, total -> setProgressAsync(workDataOf(KEY_DONE to done, KEY_TOTAL to total)) }
            cache.trim()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: MediaUnavailableException) {
            SafeLogger.w(TAG, e) { "media expired on the server; not retrying" }
            Result.failure()
        } catch (e: MediaIntegrityException) {
            SafeLogger.e(TAG, e) { "download failed integrity checks" }
            Result.failure()
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "download interrupted, attempt=$runAttemptCount" }
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "MediaDownloadWorker"
        const val KEY_ATTACHMENT_ID = "attachment_id"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"

        fun uniqueName(id: Ulid) = "aether.media.download.$id"
    }
}

@Singleton
class MediaDownloadScheduler @Inject constructor(@ApplicationContext private val context: Context) {
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    fun enqueue(attachmentId: Ulid, unmeteredOnly: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<MediaDownloadWorker>()
            .setInputData(workDataOf(MediaDownloadWorker.KEY_ATTACHMENT_ID to attachmentId.toString()))
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniqueWork(MediaDownloadWorker.uniqueName(attachmentId), ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(attachmentId: Ulid) {
        workManager.cancelUniqueWork(MediaDownloadWorker.uniqueName(attachmentId))
    }
}
