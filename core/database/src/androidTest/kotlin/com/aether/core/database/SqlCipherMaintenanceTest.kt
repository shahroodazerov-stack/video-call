package com.aether.core.database

import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.maintenance.DatabaseMaintenance
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.search.MessageSearchEngine
import com.aether.core.database.search.MessageSearchQuery
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Maintenance on the real SQLCipher build: deleted history gives its space back and search survives `VACUUM`. */
@RunWith(AndroidJUnit4::class)
class SqlCipherMaintenanceTest {
    private val db = SqlCipherTestDatabases.open(NAME)
    private val sql get() = db.openHelper.writableDatabase
    private val ulids = UlidGenerator(FakeClock())
    private val chatId = ulids.next()

    @After
    fun tearDown() {
        db.close()
        SqlCipherTestDatabases.context.deleteDatabase(NAME)
    }

    private fun pragma(name: String): Long = sql.query("PRAGMA $name").use { c ->
        c.moveToFirst()
        c.getLong(0)
    }

    @Test
    fun deletedHistoryIsReclaimedAndSearchStillWorks() = runBlocking {
        db.chatDao().insert(ChatEntity(id = chatId, type = ChatType.GROUP, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH))
        val filler = "lorem ipsum dolor sit amet ".repeat(150)
        var ts = 1_700_000_000_000L
        repeat(MESSAGES / BATCH) { b ->
            val batch = List(BATCH) { i ->
                MessageEntity(
                    id = ulids.next(),
                    chatId = chatId,
                    senderUserId = "u$i",
                    isOutgoing = false,
                    type = MessageType.TEXT,
                    body = if (b == 0 && i == 0) "keep the lighthouse note" else "$b $i $filler",
                    status = MessageStatus.RECEIVED,
                    timestamp = Instant.ofEpochMilli(ts++),
                )
            }
            db.withTransaction { db.messageDao().insertAll(batch) }
        }
        sql.execSQL("DELETE FROM messages WHERE body LIKE '%lorem%'")
        val autoVacuum = pragma("auto_vacuum")
        val before = pragma("page_count") * pragma("page_size")
        val search = MessageSearchEngine(db)

        val report = DatabaseMaintenance(db, search).run(diskFreeBytes = Long.MAX_VALUE)

        val after = pragma("page_count") * pragma("page_size")
        Log.i(TAG, "auto_vacuum=$autoVacuum, $before B before, $after B after, $report")
        assertTrue(report.indexConsistent)
        assertEquals(0L, pragma("freelist_count"))
        assertTrue("file still holds the deleted history: $before -> $after", after * 4 < before)
        if (autoVacuum == 0L) assertTrue("free pages were reclaimed by VACUUM", report.vacuumed)
        assertEquals(1, search.search(MessageSearchQuery("lighthouse")).size)
    }

    private companion object {
        const val TAG = "SqlCipherMaintenance"
        const val NAME = "sqlcipher-maintenance.db"
        const val MESSAGES = 4_000
        const val BATCH = 500
    }
}
