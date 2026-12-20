package com.aether.core.database.maintenance

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aether.core.common.id.Ulid
import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import com.aether.core.database.search.MessageSearchEngine
import com.aether.core.database.search.MessageSearchQuery
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseMaintenanceTest {
    private val data = TestData()
    private val db = TestDatabases.onDisk("maintenance-test.db", data.clock)
    private val sql: SupportSQLiteDatabase = db.openHelper.writableDatabase
    private val search = MessageSearchEngine(db)
    private val maintenance = DatabaseMaintenance(db, search)
    private val chat: Ulid = data.ulid()

    init {
        sql.insert(
            "chats",
            CONFLICT_ABORT,
            ContentValues().apply {
                put("id", chat.toString())
                put("type", 1)
                listOf("unread_count", "unread_mention_count", "is_marked_unread", "is_archived", "is_locked").forEach { put(it, 0) }
                listOf("mute_mentions_override", "is_screen_secure", "created_at", "updated_at", "hlc").forEach { put(it, 0) }
            },
        )
    }

    @After
    fun tearDown() = db.close()

    private fun insertMessage(body: String) {
        data.clock.advanceBy(1_000)
        sql.insert(
            "messages",
            CONFLICT_ABORT,
            ContentValues().apply {
                put("id", data.ulid().toString())
                put("chat_id", chat.toString())
                put("sender_user_id", "alice")
                put("is_outgoing", 0)
                put("type", 1)
                put("body", body)
                put("status", 9)
                put("timestamp", data.clock.nowMillis())
                put("is_view_once", 0)
                listOf("thread_reply_count", "forward_count", "edit_version", "is_revoked", "is_silent").forEach { put(it, 0) }
                listOf("mentions_everyone", "view_count", "hlc").forEach { put(it, 0) }
            },
        )
    }

    @Test
    fun vacuumNeedsEnoughFreePagesAndDiskHeadroom() {
        val mib = 1024L * 1024
        assertTrue(DatabaseMaintenance.shouldVacuum(sizeBytes = 40 * mib, freeBytes = 10 * mib, diskFreeBytes = 80 * mib))
        assertFalse("under 8 MiB free", DatabaseMaintenance.shouldVacuum(20 * mib, 7 * mib, 1_000 * mib))
        assertFalse("under a quarter of the file", DatabaseMaintenance.shouldVacuum(100 * mib, 20 * mib, 1_000 * mib))
        assertFalse("no room for the copy", DatabaseMaintenance.shouldVacuum(40 * mib, 20 * mib, 79 * mib))
    }

    @Test
    fun indexIsMergedAndCheckedAndSearchStillWorks() = runTest {
        repeat(200) { insertMessage("message $it about the harbour") }
        insertMessage("keep the lighthouse note")
        val report = maintenance.run(diskFreeBytes = Long.MAX_VALUE)
        assertTrue(report.indexConsistent)
        assertTrue(report.sizeBytes > 0)
        assertEquals(1, search.search(MessageSearchQuery("lighthouse")).size)
    }

    @Test
    fun aSmallDatabaseIsLeftAlone() = runTest {
        repeat(10) { insertMessage("short message $it") }
        sql.execSQL("DELETE FROM messages")
        val report = maintenance.run(diskFreeBytes = Long.MAX_VALUE)
        assertFalse(report.vacuumed)
        assertTrue(report.indexConsistent)
    }
}
