package com.aether.core.sync.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupQuotaExceededException
import com.aether.core.crypto.backup.BackupResult
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.sync.backup.StoredBackupKeySource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clock = FakeClock(9_000L)
    private val keys = StoredBackupKeySource(InMemorySecureBlobStore(), clock)
    private val engine = mockk<BackupEngine>()

    private fun worker(attempt: Int = 0) = TestListenableWorkerBuilder<BackupWorker>(context)
        .setRunAttemptCount(attempt)
        .setWorkerFactory(
            object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, params: WorkerParameters): ListenableWorker =
                    BackupWorker(appContext, params, engine, keys)
            },
        )
        .build()

    @Test
    fun disabledBackupsSucceedWithoutTouchingTheEngine(): Unit = runBlocking {
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        coVerify(exactly = 0) { engine.createBackup(any(), any()) }
    }

    @Test
    fun aCompletedBackupAdvancesTheSequence(): Unit = runBlocking {
        keys.enableWithPasskeyPrf(ByteArray(32) { 1 })
        coEvery { engine.createBackup(any(), 1L) } returns BackupResult("ab", 1L, 3, 2, 100L, ByteArray(32))
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertEquals(1L, keys.settings.value.lastSequence)
        assertEquals(9_000L, keys.settings.value.lastCompletedAtMillis)
        assertEquals(2L, keys.nextSequence())
    }

    @Test
    fun interruptedBackupsRetryUntilTheAttemptBudgetIsSpent(): Unit = runBlocking {
        keys.enableWithPasskeyPrf(ByteArray(32) { 1 })
        coEvery { engine.createBackup(any(), any()) } throws IOException("network lost")
        assertEquals(ListenableWorker.Result.retry(), worker(attempt = 0).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker(attempt = BackupWorker.MAX_ATTEMPTS).doWork())
        assertEquals(0L, keys.settings.value.lastSequence)
    }

    @Test
    fun aBackupThatCannotFitTheQuotaIsNotRetried(): Unit = runBlocking {
        keys.enableWithPasskeyPrf(ByteArray(32) { 1 })
        coEvery { engine.createBackup(any(), any()) } throws BackupQuotaExceededException("full")
        assertEquals(ListenableWorker.Result.failure(), worker(attempt = 0).doWork())
        assertEquals(0L, keys.settings.value.lastSequence)
    }
}
