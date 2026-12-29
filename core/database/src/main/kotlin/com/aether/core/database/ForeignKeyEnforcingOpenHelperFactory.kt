package com.aether.core.database

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.aether.core.common.log.SafeLogger

/**
 * Memory-bounding SQLite/SQLCipher PRAGMA helpers.
 *
 * Caps per-connection page cache RAM (`PRAGMA cache_size`), keeps temporary B-trees off heap
 * (`PRAGMA temp_store = FILE`), bounds WAL growth (`PRAGMA journal_size_limit`), and releases
 * cached pages on demand (`PRAGMA shrink_memory`) during `onTrimMemory` / backgrounding.
 */
object AetherDatabaseMemory {
    /** Negative values specify kibibytes in SQLite (`-2000` = 2 MiB normal, `-512` = 512 KiB Eco). */
    const val STANDARD_CACHE_SIZE_KIB = -2000
    const val ECO_CACHE_SIZE_KIB = -512
    const val JOURNAL_SIZE_LIMIT_BYTES = 4 * 1024 * 1024

    @Volatile
    var ecoBudgetEnabled: Boolean = false

    fun applyConnectionPragmas(db: SupportSQLiteDatabase, eco: Boolean = ecoBudgetEnabled) {
        val cacheSize = if (eco) ECO_CACHE_SIZE_KIB else STANDARD_CACHE_SIZE_KIB
        runPragma(db, "PRAGMA cache_size = $cacheSize")
        runPragma(db, "PRAGMA temp_store = FILE")
        runPragma(db, "PRAGMA journal_size_limit = $JOURNAL_SIZE_LIMIT_BYTES")
    }

    /** Reclaims free SQLite/SQLCipher page-cache memory immediately (safe to call on trim-memory). */
    fun shrinkMemory(db: SupportSQLiteDatabase): Boolean = runPragma(db, "PRAGMA shrink_memory")

    private fun runPragma(db: SupportSQLiteDatabase, sql: String): Boolean = runCatching {
        db.query(sql).use { cursor -> cursor.moveToFirst() }
        true
    }.getOrDefault(false)
}

/**
 * Wraps any [SupportSQLiteOpenHelper.Factory] (SQLCipher in production, framework SQLite in JVM tests) so
 * that `PRAGMA foreign_keys` and bounded memory PRAGMAs are applied in `onConfigure` — before Room creates,
 * migrates or opens the schema, and for every connection of the WAL pool (SQLite disables foreign keys by
 * default per connection).
 *
 * It also replaces the default corruption policy. The stock `onCorruption` deletes the database file; for an
 * encrypted store a wrong or temporarily unavailable key looks exactly like corruption, so auto-deleting would wipe
 * the user's entire history. The file is kept and the error propagates to the caller, which can retry with the
 * correct key or restore from the encrypted backup (Phase 057).
 */
class ForeignKeyEnforcingOpenHelperFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val wrapped = SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name)
            .callback(ForeignKeyCallback(configuration.callback))
            .noBackupDirectory(configuration.useNoBackupDirectory)
            .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
            .build()
        return delegate.create(wrapped)
    }
}

private class ForeignKeyCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {
    override fun onConfigure(db: SupportSQLiteDatabase) {
        delegate.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        AetherDatabaseMemory.applyConnectionPragmas(db)
    }

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) = delegate.onOpen(db)

    override fun onCorruption(db: SupportSQLiteDatabase) {
        SafeLogger.e(TAG) { "database reported corruption or an invalid key; keeping the file for recovery" }
    }

    private companion object {
        const val TAG = "AetherDatabase"
    }
}
