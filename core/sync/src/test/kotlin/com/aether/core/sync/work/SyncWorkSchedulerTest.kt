package com.aether.core.sync.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.serverFrame
import com.aether.core.proto.wire.serverReceipt
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.engine.BackgroundCatchUp
import com.aether.core.sync.engine.RelayLink
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.outbox.PassThroughSealer
import com.aether.core.sync.testing.Fixtures
import com.aether.core.sync.testing.TestTransactions
import com.aether.core.sync.testing.inMemoryDatabase
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncWorkSchedulerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clock = FakeClock()
    private val fx = Fixtures(clock)
    private val db = inMemoryDatabase(clock)
    private var sent = 0
    private val outbox = OutboxProcessor(
        TestTransactions(db), db.outboxDao(), db.messageDao(), HybridLogicalClock(clock), PassThroughSealer(),
        { _, frame ->
            sent++
            serverFrame { receipt = serverReceipt { messageId = frame.send.id } }
        },
        clock, SingleAetherDispatchers(Dispatchers.Unconfined),
    )
    private var connected = true
    private val catchUp = BackgroundCatchUp(
        object : RelayLink {
            override suspend fun revive() = Unit

            override suspend fun awaitUp() {
                if (!connected) awaitCancellation()
            }
        },
        mockk(),
        outbox,
        { true },
    )
    private lateinit var workManager: WorkManager
    private lateinit var scheduler: SyncWorkScheduler

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        workManager = WorkManager.getInstance(context)
        scheduler = SyncWorkScheduler({ workManager }, db.outboxDao(), clock)
    }

    @After
    fun tearDown() = db.close()

    private fun infos(name: String): List<WorkInfo> = workManager.getWorkInfosForUniqueWork(name).get()

    @Test
    fun periodicBackupRequiresUnmeteredNetworkAndCharging() {
        scheduler.schedulePeriodic()
        val backup = infos(SyncWorkScheduler.BACKUP_PERIODIC).single()
        assertEquals(NetworkType.UNMETERED, backup.constraints.requiredNetworkType)
        assertTrue(backup.constraints.requiresCharging())
        assertTrue(backup.constraints.requiresBatteryNotLow())
        assertEquals(1, workManager.getWorkInfosForUniqueWork("aether.prekey.replenish.periodic").get().size)
        val maintenance = infos(SyncWorkScheduler.MAINTENANCE_PERIODIC).single()
        assertTrue(maintenance.constraints.requiresDeviceIdle())
        assertTrue(maintenance.constraints.requiresCharging())
    }

    @Test
    fun pendingRowsArmAFlushAndChainsAreOrdered(): Unit = runBlocking {
        scheduler.rearmOutboxFlush()
        assertTrue("nothing pending, nothing armed", infos(SyncWorkScheduler.OUTBOX_FLUSH).isEmpty())
        val chat = fx.seedChat(db)
        outbox.enqueueMessage(fx.outgoing(chat.id, "later"), listOf(Fixtures.PEER), byteArrayOf(1))
        scheduler.rearmOutboxFlush()
        val flush = infos(SyncWorkScheduler.OUTBOX_FLUSH).single()
        assertEquals(NetworkType.CONNECTED, flush.constraints.requiredNetworkType)

        scheduler.backupNow()
        val chain = infos(SyncWorkScheduler.BACKUP_CHAIN)
        assertEquals(2, chain.size)
        val blocked = chain.single { it.state == WorkInfo.State.BLOCKED }
        assertTrue(blocked.tags.any { it.endsWith("BackupWorker") })

        scheduler.afterRegistration()
        assertEquals(2, infos(SyncWorkScheduler.REGISTRATION_CHAIN).size)
    }

    @Test
    fun messagesAreCheckedForOftenOnlyWhereNoPushArrives() {
        scheduler.scheduleMessageFetch(pushAvailable = false)
        val fetch = infos(SyncWorkScheduler.MESSAGE_FETCH).single()
        assertEquals(NetworkType.CONNECTED, fetch.constraints.requiredNetworkType)
        assertEquals(15 * 60_000L, fetch.periodicityInfo!!.repeatIntervalMillis)
        scheduler.scheduleMessageFetch(pushAvailable = true)
        assertEquals(4 * 3_600_000L, infos(SyncWorkScheduler.MESSAGE_FETCH).single().periodicityInfo!!.repeatIntervalMillis)
    }

    private fun flushWorker() = TestListenableWorkerBuilder<OutboxFlushWorker>(context)
        .setWorkerFactory(
            object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, params: WorkerParameters): ListenableWorker =
                    OutboxFlushWorker(appContext, params, outbox, scheduler, catchUp)
            },
        )
        .build()

    @Test
    fun flushWorkerIsRetriedWhenThereIsNoConnection() = runTest {
        connected = false
        assertEquals(ListenableWorker.Result.retry(), flushWorker().doWork())
        assertEquals(0, sent)
    }

    @Test
    fun flushWorkerDrainsTheOutbox(): Unit = runBlocking {
        val chat = fx.seedChat(db)
        outbox.enqueueMessage(fx.outgoing(chat.id, "from the background"), listOf(Fixtures.PEER), byteArrayOf(1))
        assertEquals(ListenableWorker.Result.success(), flushWorker().doWork())
        assertEquals(1, sent)
        assertTrue(infos(SyncWorkScheduler.OUTBOX_FLUSH).isEmpty())
    }
}
