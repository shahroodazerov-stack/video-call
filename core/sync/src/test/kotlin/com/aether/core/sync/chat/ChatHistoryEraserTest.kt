package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.TransferState
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Clearing or deleting a chat removes its messages and shreds their media files from disk. */
@RunWith(RobolectricTestRunner::class)
class ChatHistoryEraserTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val h = ChatHarness()
    private val db = h.db
    private val eraser = ChatHistoryEraser(
        db.chatDao(),
        db.attachmentDao(),
        db.groupDao(),
        SecureFileShredder(db.attachmentDao(), SingleAetherDispatchers(Dispatchers.Unconfined)),
        { Fixtures.SELF },
        h.clock,
    )

    @After
    fun tearDown() = h.close()

    private suspend fun messageWithFile(chatId: Ulid): File {
        val file = tmp.newFile().apply { writeBytes(ByteArray(64) { 7 }) }
        val bundle = h.fx.outgoing(chatId, "photo")
        val attachment = AttachmentEntity(
            id = h.fx.ulids.next(),
            messageId = bundle.message.id,
            kind = AttachmentKind.IMAGE,
            mimeType = "image/jpeg",
            sizeBytes = file.length(),
            localPath = file.absolutePath,
            transferState = TransferState.DOWNLOADED,
            createdAt = h.fx.now(),
            updatedAt = h.fx.now(),
        )
        db.messageDao().insertBundle(bundle.copy(attachments = listOf(attachment)))
        return file
    }

    private suspend fun group(selfStatus: MemberStatus): Ulid {
        val id = h.fx.ulids.next()
        val at = h.fx.now()
        db.userDao().upsertAll(listOf(h.fx.user(Fixtures.SELF), h.fx.user(Fixtures.PEER)))
        db.groupDao().create(
            ChatEntity(id = id, type = ChatType.GROUP, title = "Team", createdAt = at, updatedAt = at),
            GroupEntity(id = id, chatId = id, name = "Team", createdBy = Fixtures.PEER, createdAt = at, updatedAt = at),
            listOf(
                GroupMemberEntity(id, Fixtures.PEER, GroupRole.OWNER, MemberStatus.ACTIVE, joinedAt = at),
                GroupMemberEntity(id, Fixtures.SELF, GroupRole.MEMBER, selfStatus, joinedAt = at),
            ),
        )
        return id
    }

    @Test
    fun `clearing history keeps the chat but removes messages and media files`() = runBlocking<Unit> {
        val chat = h.fx.seedChat(db)
        val file = messageWithFile(chat.id)

        eraser.clearHistory(chat.id)

        assertNotNull(db.chatDao().get(chat.id))
        assertTrue(db.attachmentDao().localPathsOf(chat.id, 0).isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `deleting a direct chat removes it and its media`() = runBlocking<Unit> {
        val chat = h.fx.seedChat(db)
        val file = messageWithFile(chat.id)

        assertTrue(eraser.deleteChat(chat.id))

        assertNull(db.chatDao().get(chat.id))
        assertFalse(file.exists())
        assertFalse(eraser.deleteChat(chat.id))
    }

    @Test
    fun `a group can only be deleted after leaving it`() = runBlocking<Unit> {
        val active = group(MemberStatus.ACTIVE)
        val file = messageWithFile(active)
        assertFalse(eraser.deleteChat(active))
        assertNotNull(db.chatDao().get(active))
        assertTrue(file.exists())

        val left = group(MemberStatus.LEFT)
        assertTrue(eraser.deleteChat(left))
        assertNull(db.chatDao().get(left))
        assertEquals(null, db.groupDao().getByChat(left))
    }
}
