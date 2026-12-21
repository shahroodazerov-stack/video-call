package com.aether.core.media.autodownload

import com.aether.core.common.id.Ulid
import com.aether.core.database.model.TransferState
import com.aether.core.media.testing.MediaDbFixture
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class IncomingMediaWatcherTest {
    private val fixture = MediaDbFixture()
    private val decided = mutableListOf<Ulid>()

    @After
    fun tearDown() = fixture.close()

    private suspend fun incoming(age: Duration = Duration.ZERO): Ulid {
        val file = File.createTempFile("incoming", ".bin").apply { deleteOnExit() }
        val id = fixture.newOutgoingAttachment(file)
        val row = fixture.db.attachmentDao().get(id)!!
        val at = row.createdAt.minus(age)
        fixture.db.attachmentDao().upsert(
            row.copy(localPath = null, remoteId = "remote-$id", transferState = TransferState.REMOTE, createdAt = at, updatedAt = at),
        )
        return id
    }

    @Test
    fun everyNewIncomingAttachmentIsDecidedOnceAndOldHistoryIsLeftAlone(): Unit = runBlocking {
        val history = incoming(age = Duration.ofDays(2))
        val justBefore = incoming(age = Duration.ofMinutes(1))
        val watcher = IncomingMediaWatcher(fixture.db.attachmentDao(), fixture.clock) { id ->
            synchronized(decided) { decided += id }
        }
        val job = watcher.start(CoroutineScope(coroutineContext + Dispatchers.Default))
        withTimeout(10_000) { while (synchronized(decided) { decided.isEmpty() }) delay(20) }

        val later = incoming()
        withTimeout(10_000) { while (synchronized(decided) { later !in decided }) delay(20) }
        // Another write to the table (a download's progress) must not decide anything twice.
        val dao = fixture.db.attachmentDao()
        dao.updateTransfer(justBefore, TransferState.REMOTE, 10, dao.get(justBefore)!!.updatedAt)
        delay(200)
        job.cancel()

        assertEquals(listOf(justBefore, later), synchronized(decided) { decided.toList() })
        assertEquals(false, history in decided)
    }
}
