package com.aether.core.database.dao

import com.aether.core.database.TestData
import com.aether.core.database.TestDatabases
import com.aether.core.database.model.TransferState
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AttachmentCleanupDaoTest {
    private val data = TestData()
    private val db = TestDatabases.inMemory(data.clock)
    private val attachments = db.attachmentDao()

    @After
    fun tearDown() = db.close()

    @Test
    fun cleanupForgetsOnlyFilesTheServerHasACopyOf() = runTest {
        val chat = data.chat()
        db.chatDao().insert(chat)
        val message = data.message(chat.id, "media")
        db.messageDao().insert(message)
        val unsent = data.attachment(message.id, position = 0, localPath = "/files/unsent")
            .copy(remoteId = null, transferState = TransferState.PENDING_UPLOAD)
        val sent = data.attachment(message.id, position = 1, localPath = "/files/sent")
            .copy(remoteId = "remote", transferState = TransferState.UPLOADED)
        attachments.upsert(unsent)
        attachments.upsert(sent)

        assertEquals(listOf("/files/sent"), attachments.clearablePathsOf(chat.id, 0))
        assertEquals(1, attachments.clearLocalFiles(chat.id, 0, data.now()))

        assertEquals("/files/unsent", attachments.get(unsent.id)!!.localPath)
        assertEquals(TransferState.PENDING_UPLOAD, attachments.get(unsent.id)!!.transferState)
        assertNull(attachments.get(sent.id)!!.localPath)
        assertEquals(TransferState.REMOTE, attachments.get(sent.id)!!.transferState)
    }
}
