package com.aether.core.database.dao

import com.aether.core.database.AetherDatabase
import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Queries that run on every chat open, read receipt or incoming message must not read a chat's whole history: with a
 * long one that costs more each time. Their plans are checked on the SQL Room actually runs.
 */
@RunWith(RobolectricTestRunner::class)
class LargeHistoryQueryPlanTest {
    private val data = TestData()
    // Room may log invalidation queries while planOf scans the recorded SQL.
    private val statements = CopyOnWriteArrayList<String>()
    private val db: AetherDatabase = TestDatabases.inMemoryWithQueryLog(data.clock) { statements += it }
    private val chatId = data.ulid()

    @After
    fun tearDown() = db.close()

    /** The query plan of the statement [block] ran that contains [fragment]. */
    private suspend fun planOf(fragment: String, block: suspend () -> Unit): String {
        statements.clear()
        block()
        val sql = statements.first { fragment in it }
        val args = arrayOfNulls<Any>(sql.count { it == '?' })
        return db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql", args).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("detail"))) }.joinToString("; ")
        }
    }

    private fun assertNoHistoryRead(plan: String) {
        assertTrue(plan, "index_messages_chat_" !in plan && "TEMP B-TREE" !in plan)
    }

    @Test
    fun latestReceivedMessagesAreFoundFromTheNewestBackwards() = runTest {
        assertNoHistoryRead(planOf("ORDER BY local_id DESC") { db.messageDao().lastReceived(chatId, 3) })
    }

    @Test
    fun ownMessagesFromAGivenOneAreFoundById() = runTest {
        assertNoHistoryRead(planOf("is_outgoing = 1 AND type !=") { db.messageDao().sentFrom(chatId, data.ulid(), 10) })
    }

    @Test
    fun scheduledMessagesAreFoundByTheirSchedule() = runTest {
        val plan = planOf("scheduled_at > 0") { db.messageDao().observeScheduled(chatId).first() }
        assertNoHistoryRead(plan)
        assertTrue(plan, "index_messages_scheduled_at" in plan)
    }

    @Test
    fun aReadFromAnotherDeviceCountsOnlyNewerMessages() = runTest {
        val plan = planOf("UPDATE chats") { db.chatDao().applyRemoteRead(chatId, data.ulid(), data.now(), 1) }
        assertNoHistoryRead(plan)
    }
}
