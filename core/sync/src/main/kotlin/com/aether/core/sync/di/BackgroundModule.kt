package com.aether.core.sync.di

import android.content.Context
import androidx.work.WorkManager
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.crypto.backup.BackupBlobStore
import com.aether.core.crypto.backup.BackupRestoreSink
import com.aether.core.crypto.backup.BackupSnapshotSource
import com.aether.core.database.AetherDatabase
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.BandwidthDao
import com.aether.core.database.dao.OutboxDao
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.metering.BandwidthMeter
import com.aether.core.sync.backup.DatabaseRestoreSink
import com.aether.core.sync.backup.DatabaseSnapshotSource
import com.aether.core.sync.backup.HttpBackupBlobStore
import com.aether.core.sync.metering.BandwidthRecorder
import com.aether.core.sync.work.SyncWorkScheduler
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

/**
 * Backup storage and WorkManager wiring. Requires a `BackupKeySource` binding (backup feature) and the app's
 * `HiltWorkerFactory` (`Configuration.Provider`) so `OutboxFlushWorker`/`BackupWorker` get their dependencies.
 * Call `SyncWorkScheduler.schedulePeriodic()` and `watchOutbox(scope)` at app start.
 */
@Module
@InstallIn(SingletonComponent::class)
object BackgroundModule {
    @Provides
    @Singleton
    fun provideBackupBlobStore(http: AuthenticatedHttp): BackupBlobStore = HttpBackupBlobStore(http)

    @Provides
    fun provideSnapshotSource(
        database: AetherDatabase,
        @ApplicationContext context: Context,
        dispatchers: AetherDispatchers,
    ): BackupSnapshotSource = DatabaseSnapshotSource(database, File(context.noBackupFilesDir, "backup-spool"), dispatchers)

    /** One per restore: it holds the key of its spool files. */
    @Provides
    fun provideRestoreSink(
        database: AetherDatabase,
        transaction: DatabaseTransactionRunner,
        @ApplicationContext context: Context,
        clock: Clock,
        dispatchers: AetherDispatchers,
    ): BackupRestoreSink = DatabaseRestoreSink(database, transaction, File(context.noBackupFilesDir, "restore-spool"), clock, dispatchers)

    @Provides
    @Singleton
    fun provideSyncWorkScheduler(@ApplicationContext context: Context, outbox: OutboxDao, clock: Clock): SyncWorkScheduler =
        SyncWorkScheduler({ WorkManager.getInstance(context) }, outbox, clock)

    @Provides
    @Singleton
    fun provideBandwidthRecorder(
        meter: BandwidthMeter,
        dao: BandwidthDao,
        clock: Clock,
        dispatchers: AetherDispatchers,
    ): BandwidthRecorder = BandwidthRecorder(meter, dao, clock, dispatchers)
}
