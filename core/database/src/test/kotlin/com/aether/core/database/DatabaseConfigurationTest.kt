package com.aether.core.database

import com.aether.core.common.time.FakeClock
import com.aether.core.database.entity.DbMetaEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseConfigurationTest {
    private val clock = FakeClock(startMillis = 1_750_000_000_000L)
    private val db = TestDatabases.onDisk("config-test.db", clock)

    @After
    fun tearDown() = db.close()

    @Test
    fun walJournalingIsEnabled() {
        val mode = db.openHelper.writableDatabase.query("PRAGMA journal_mode").use { c ->
            c.moveToFirst()
            c.getString(0)
        }
        assertEquals("wal", mode.lowercase())
    }

    @Test
    fun foreignKeysAreEnforced() {
        val enabled = db.openHelper.writableDatabase.query("PRAGMA foreign_keys").use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
        assertEquals(1, enabled)
    }

    @Test
    fun creationTimestampIsRecordedOnCreate() = runTest {
        val meta = db.dbMetaDao().get(DbMetaEntity.KEY_CREATED_AT)
        assertEquals("1750000000000", meta?.value)
        assertEquals(1_750_000_000_000L, meta?.updatedAt?.toEpochMilli())
    }

    @Test
    fun schemaVersionMatchesExportedSchema() {
        val version = db.openHelper.writableDatabase.version
        assertEquals(AetherDatabase.VERSION, version)
        assertTrue(TestDatabases.context.assets.list("com.aether.core.database.AetherDatabase")!!.contains("$version.json"))
    }

    @Test
    fun boundedCacheSizeAndShrinkMemoryWork() {
        val sqlite = db.openHelper.writableDatabase
        AetherDatabaseMemory.applyConnectionPragmas(sqlite, eco = false)
        val standardCache = sqlite.query("PRAGMA cache_size").use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
        assertEquals(AetherDatabaseMemory.STANDARD_CACHE_SIZE_KIB, standardCache)

        AetherDatabaseMemory.applyConnectionPragmas(sqlite, eco = true)
        val ecoCache = sqlite.query("PRAGMA cache_size").use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
        assertEquals(AetherDatabaseMemory.ECO_CACHE_SIZE_KIB, ecoCache)
        assertTrue(AetherDatabaseMemory.shrinkMemory(sqlite))
    }
}
