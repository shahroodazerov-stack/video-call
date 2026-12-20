package com.aether.core.database.migration

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherMigrations
import com.aether.core.database.TestDatabases
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Migration scaffold (Phase 018). Version 1 is the baseline: the database built from the exported schema JSON must
 * be accepted by the compiled Room schema (identity hash match). Every migration later registered in
 * [AetherMigrations.ALL] is replayed from its start version and validated against the exported target schema.
 */
@RunWith(RobolectricTestRunner::class)
class AetherMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AetherDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun baselineSchemaFromJsonOpensWithCompiledRoomSchema() {
        helper.createDatabase(DB_NAME, 1).use { db ->
            db.execSQL(
                "INSERT INTO chats (id, type, unread_count, unread_mention_count, is_marked_unread, is_archived, is_locked, " +
                    "mute_mentions_override, is_screen_secure, created_at, updated_at, hlc) " +
                    "VALUES ('01J0000000000000000000CHAT', 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)",
            )
        }
        val room = Room.databaseBuilder(TestDatabases.context, AetherDatabase::class.java, DB_NAME)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .apply { AetherMigrations.ALL.forEach { addMigrations(it) } }
            .allowMainThreadQueries()
            .build()
        try {
            val chats = runBlocking { room.chatDao().observeChatList(archived = false, includeLocked = false).first() }
            assertEquals(1, chats.size)
        } finally {
            room.close()
        }
    }

    @Test
    fun everyRegisteredMigrationProducesTheExportedSchema() {
        AetherMigrations.ALL.forEach { migration ->
            val name = "migration-${migration.startVersion}-${migration.endVersion}.db"
            helper.createDatabase(name, migration.startVersion).close()
            helper.runMigrationsAndValidate(name, migration.endVersion, true, migration).close()
        }
        val versions = AetherMigrations.ALL.map { it.endVersion }
        assertTrue("migrations must end at the current version", versions.isEmpty() || versions.max() == AetherDatabase.VERSION)
    }

    /** 2 → 3 (Phases 161–162): existing stories survive and gain empty media-pointer columns. */
    @Test
    fun storiesSurviveMigrationToVersion3() {
        val name = "migration-2-3-stories.db"
        helper.createDatabase(name, 2).use { db ->
            db.execSQL(
                "INSERT INTO stories (id, author_user_id, is_outgoing, media_type, body, transfer_state, audience, created_at, " +
                    "expires_at, view_count) VALUES ('01J0000000000000000000STRY', '01J00000000000000000000USR', 0, 3, 'hello', 4, 1, " +
                    "1000, 86401000, 2)",
            )
        }
        helper.runMigrationsAndValidate(name, 3, true, AetherMigrations.MIGRATION_2_3).use { db ->
            db.query("SELECT body, view_count, size_bytes, sha256, preview_remote_id, preview_local_path FROM stories").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("hello", c.getString(0))
                assertEquals(2, c.getInt(1))
                (2..5).forEach { assertTrue("column $it starts empty", c.isNull(it)) }
            }
        }
    }

    /** 3 → 4: a timer set before the upgrade survives with stamp 0, so the first synced change replaces it. */
    @Test
    fun timersSurviveMigrationToVersion4() {
        val name = "migration-3-4-timer.db"
        helper.createDatabase(name, 3).use { db ->
            db.execSQL(
                "INSERT INTO chats (id, type, unread_count, unread_mention_count, is_marked_unread, is_archived, is_locked, " +
                    "mute_mentions_override, disappearing_timer_seconds, is_screen_secure, created_at, updated_at, hlc) " +
                    "VALUES ('01J0000000000000000000CHAT', 1, 0, 0, 0, 0, 0, 0, 3600, 0, 0, 0, 0)",
            )
        }
        helper.runMigrationsAndValidate(name, 4, true, AetherMigrations.MIGRATION_3_4).use { db ->
            db.query("SELECT disappearing_timer_seconds, disappearing_timer_hlc FROM chats").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(3600L, c.getLong(0))
                assertEquals(0L, c.getLong(1))
            }
        }
    }

    private companion object {
        const val DB_NAME = "migration-baseline.db"
    }
}
