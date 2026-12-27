package com.aether.app.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.aether.app.platform.shortcuts.ConversationShortcuts
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.ReceivedMessageRef
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.prefs.NotificationPreferences
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.push.IncomingMessage
import com.aether.core.sync.push.VisibleChat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A chat hidden in the vault never shows its name, text, shortcut or a link to it in a notification. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VaultNotificationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val now = Instant.parse("2026-12-21T10:00:00Z")
    private val chatId = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val messageId = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KE")
    private val chats = mockk<ChatDao>()
    private val messages = mockk<MessageDao>()
    private val shortcuts = mockk<ConversationShortcuts>(relaxed = true)

    private fun notifier(): AndroidMessageNotifier {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = mockk<NotificationPreferencesRepository> { every { preferences } returns flowOf(NotificationPreferences()) }
        val accounts = mockk<AccountStore> { every { state } returns MutableStateFlow(AccountState.Unregistered) }
        return AndroidMessageNotifier(
            context,
            messages,
            chats,
            prefs,
            accounts,
            FakeClock(now.toEpochMilli()),
            shortcuts,
            VisibleChat(),
            mockk(relaxed = true),
        )
    }

    private fun seed(locked: Boolean) {
        val chat = ChatEntity(id = chatId, type = ChatType.DIRECT, peerUserId = "ada", isLocked = locked, createdAt = now, updatedAt = now)
        coEvery { chats.get(chatId) } returns chat
        coEvery { messages.lastReceived(chatId, any()) } returns emptyList()
        val message = MessageEntity(
            id = messageId,
            chatId = chatId,
            senderUserId = "ada",
            isOutgoing = false,
            type = MessageType.TEXT,
            body = "meet at the usual place",
            status = MessageStatus.RECEIVED,
            timestamp = now,
        )
        coEvery { messages.getWithRelations(messageId) } returns mockk(relaxed = true) {
            every { this@mockk.message } returns message
            every { sender } returns UserEntity(id = "ada", displayName = "Ada", createdAt = now, updatedAt = now)
            every { mentions } returns emptyList()
            every { replyTo } returns null
        }
    }

    private fun posted() = shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).allNotifications

    private fun lines() = posted().single().extras.getParcelableArray(NotificationCompat.EXTRA_MESSAGES)
        .orEmpty().map { (it as android.os.Bundle).getCharSequence("text").toString() }

    private fun seedUnread(vararg bodies: String): List<MessageEntity> {
        val chat = ChatEntity(
            id = chatId,
            type = ChatType.DIRECT,
            peerUserId = "ada",
            unreadCount = bodies.size,
            createdAt = now,
            updatedAt = now,
        )
        coEvery { chats.get(chatId) } returns chat
        val all = bodies.mapIndexed { i, body ->
            MessageEntity(
                id = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7M$i"),
                chatId = chatId,
                senderUserId = "ada",
                isOutgoing = false,
                type = MessageType.TEXT,
                body = body,
                status = MessageStatus.RECEIVED,
                timestamp = now.plusSeconds(i.toLong()),
            )
        }
        all.forEach { stub(it) }
        coEvery { messages.lastReceived(chatId, any()) } returns all.reversed().map { ReceivedMessageRef(it.id, chatId, "ada") }
        return all
    }

    private fun stub(message: MessageEntity) {
        coEvery { messages.getWithRelations(message.id) } returns mockk(relaxed = true) {
            every { this@mockk.message } returns message
            every { sender } returns UserEntity(id = "ada", displayName = "Ada", createdAt = now, updatedAt = now)
            every { mentions } returns emptyList()
            every { replyTo } returns null
        }
    }

    @Test
    fun `a later message adds to the unread ones instead of replacing them`() = runBlocking<Unit> {
        val (_, second) = seedUnread("first", "second")
        notifier().onNewMessages(listOf(IncomingMessage(second.id, "ada", null, silent = false)))

        assertEquals(listOf("first", "second"), lines())
    }

    @Test
    fun `a message deleted for everyone leaves the notification`() = runBlocking<Unit> {
        val (first, second) = seedUnread("first", "secret")
        val notifier = notifier()
        notifier.onNewMessages(listOf(IncomingMessage(second.id, "ada", null, silent = false)))

        stub(second.copy(body = null, isRevoked = true))
        notifier.onMessagesChanged(listOf(second.id))
        assertEquals(listOf("first"), lines())

        stub(first.copy(body = null, isRevoked = true))
        notifier.onMessagesChanged(listOf(first.id))
        assertEquals(0, posted().size)
    }

    @Test
    fun `a vault chat posts only a content-free notice`() = runBlocking<Unit> {
        seed(locked = true)
        notifier().onNewMessages(listOf(IncomingMessage(messageId, "ada", null, silent = false)))

        val notification = posted().single()
        val extras = notification.extras
        assertEquals("New message", extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())
        assertNull(extras.getParcelableArray(NotificationCompat.EXTRA_MESSAGES))
        assertNull(notification.shortcutId)
        assertEquals(0, notification.actions?.size ?: 0)
        coVerify(exactly = 0) { shortcuts.ensure(any()) }
    }

    @Test
    fun `a regular chat still gets its conversation notification`() = runBlocking<Unit> {
        seed(locked = false)
        notifier().onNewMessages(listOf(IncomingMessage(messageId, "ada", null, silent = false)))

        assertEquals(chatId.value, posted().single().shortcutId)
        coVerify { shortcuts.ensure(any()) }
    }
}
