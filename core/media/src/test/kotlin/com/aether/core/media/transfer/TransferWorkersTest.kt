package com.aether.core.media.transfer

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.media.cache.MediaCacheManager
import com.aether.core.media.transfer.download.MediaDownloadScheduler
import com.aether.core.media.transfer.download.MediaDownloadWorker
import com.aether.core.media.transfer.download.MediaIntegrityException
import com.aether.core.media.transfer.download.MediaUnavailableException
import com.aether.core.media.transfer.download.ResumableMediaDownloader
import com.aether.core.media.transfer.upload.MediaUploadException
import com.aether.core.media.transfer.upload.MediaUploadScheduler
import com.aether.core.media.transfer.upload.MediaUploadWorker
import com.aether.core.media.transfer.upload.ResumableMediaUploader
import com.aether.core.media.transfer.upload.UploadedMedia
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferWorkersTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val id: Ulid = UlidGenerator(FakeClock()).next()
    private val uploader = mockk<ResumableMediaUploader>()
    private val downloader = mockk<ResumableMediaDownloader>()
    private val cache = mockk<MediaCacheManager>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    private val factory = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
            when (workerClassName) {
                MediaUploadWorker::class.java.name -> MediaUploadWorker(appContext, workerParameters, uploader)
                MediaDownloadWorker::class.java.name -> MediaDownloadWorker(appContext, workerParameters, downloader, cache)
                else -> null
            }
    }

    private inline fun <reified W : ListenableWorker> worker(attachmentId: String?): W =
        TestListenableWorkerBuilder<W>(context)
            .setInputData(if (attachmentId == null) workDataOf() else workDataOf(MediaUploadWorker.KEY_ATTACHMENT_ID to attachmentId))
            .setWorkerFactory(factory)
            .build()

    private fun uploaded() =
        UploadedMedia(id, "01HSERVERMEDIAID0000000000", ByteArray(32), ByteArray(32), 10, 1, listOf(ByteArray(32)), false)

    @Test
    fun uploadWorkerMapsOutcomesToWorkResults() = runBlocking {
        coEvery { uploader.upload(id, any()) } answers {
            secondArg<(Long, Long) -> Unit>().invoke(5, 10)
            uploaded()
        }
        val ok = worker<MediaUploadWorker>(id.toString()).doWork()
        assertEquals(ListenableWorker.Result.success(workDataOf(MediaUploadWorker.KEY_MEDIA_ID to "01HSERVERMEDIAID0000000000")), ok)

        coEvery { uploader.upload(id, any()) } throws MediaUploadException("gone", permanent = true)
        assertEquals(ListenableWorker.Result.failure(), worker<MediaUploadWorker>(id.toString()).doWork())
        coEvery { uploader.upload(id, any()) } throws MediaUploadException("2G drop", permanent = false)
        assertEquals(ListenableWorker.Result.retry(), worker<MediaUploadWorker>(id.toString()).doWork())
        coEvery { uploader.upload(id, any()) } throws IOException("disk")
        assertEquals(ListenableWorker.Result.retry(), worker<MediaUploadWorker>(id.toString()).doWork())

        assertEquals(ListenableWorker.Result.failure(), worker<MediaUploadWorker>(null).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker<MediaUploadWorker>("not-a-ulid").doWork())
    }

    @Test
    fun downloadWorkerTrimsTheCacheAndRetriesOnlyTransientFailures() = runBlocking {
        coEvery { downloader.download(id, any()) } answers {
            secondArg<(Long, Long) -> Unit>().invoke(1, 2)
            File("ignored")
        }
        coEvery { cache.trim(any()) } returns 0L
        assertEquals(ListenableWorker.Result.success(), worker<MediaDownloadWorker>(id.toString()).doWork())
        coVerify { cache.trim(null) }

        coEvery { downloader.download(id, any()) } throws MediaIntegrityException("bad tag")
        assertEquals(ListenableWorker.Result.failure(), worker<MediaDownloadWorker>(id.toString()).doWork())
        coEvery { downloader.download(id, any()) } throws MediaUnavailableException("expired")
        assertEquals(ListenableWorker.Result.failure(), worker<MediaDownloadWorker>(id.toString()).doWork())
        coEvery { downloader.download(id, any()) } throws IOException("reset")
        assertEquals(ListenableWorker.Result.retry(), worker<MediaDownloadWorker>(id.toString()).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker<MediaDownloadWorker>(null).doWork())
    }

    @Test
    fun schedulersEnqueueUniqueConstrainedWorkAndCancelIt() {
        val wm = WorkManager.getInstance(context)
        MediaUploadScheduler(context).enqueue(id, unmeteredOnly = true)
        MediaUploadScheduler(context).enqueue(id)
        val uploads = wm.getWorkInfosForUniqueWork(MediaUploadWorker.uniqueName(id)).get()
        assertEquals(1, uploads.size)
        assertEquals(NetworkType.UNMETERED, uploads.single().constraints.requiredNetworkType)
        assertEquals(setOf(MediaUploadScheduler.TAG_UPLOAD, MediaUploadWorker::class.java.name), uploads.single().tags)
        MediaUploadScheduler(context).cancel(id)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfosForUniqueWork(MediaUploadWorker.uniqueName(id)).get().single().state)

        MediaDownloadScheduler(context).enqueue(id)
        val downloads = wm.getWorkInfosForUniqueWork(MediaDownloadWorker.uniqueName(id)).get()
        assertEquals(NetworkType.CONNECTED, downloads.single().constraints.requiredNetworkType)
        MediaDownloadScheduler(context).cancel(id)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfosForUniqueWork(MediaDownloadWorker.uniqueName(id)).get().single().state)
    }
}
