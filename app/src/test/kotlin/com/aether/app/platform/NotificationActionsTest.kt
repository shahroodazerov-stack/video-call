package com.aether.app.platform

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.aether.app.notifications.AndroidMessageNotifier
import com.aether.app.notifications.NotificationActions
import com.aether.app.notifications.NotificationReadReconciler
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.SendResult
import com.aether.core.sync.push.MessageNotifier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Phase 179: notification actions are real repository writes; reads from anywhere dismiss the notification. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NotificationActionsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val chatA = PlatformFixtures.id(1)
    private val chatB = PlatformFixtures.id(2)
    private val chats = mockk<ChatDao>()
    private val messageDao = mockk<MessageDao>()
    private val chatRepository = mockk<ChatRepository>(relaxed = true)
    private val messageRepository = mockk<MessageRepository>()
    private val notifier = mockk<MessageNotifier>(relaxed = true)

    private fun dispatchers(dispatcher: CoroutineDispatcher): AetherDispatchers = SingleAetherDispatchers(dispatcher)

    private fun chat(id: Ulid, unread: Int, last: Ulid? = null) = ChatEntity(
        id = id,
        type = ChatType.DIRECT,
        peerUserId = "peer",
        unreadCount = unread,
        lastMessageId = last,
        createdAt = PlatformFixtures.NOW,
        updatedAt = PlatformFixtures.NOW,
    )

    private fun post(chatId: Ulid) {
        manager.createNotificationChannel(NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val notification: Notification = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentText("x")
            .build()
        manager.notify(chatId.value, AndroidMessageNotifier.NOTIFICATION_ID, notification)
    }

    private fun incoming(id: Int, sender: String): MessageWithRelations {
        val message = mockk<MessageEntity>()
        every { message.isOutgoing } returns false
        every { message.senderUserId } returns sender
        every { message.id } returns PlatformFixtures.id(id)
        val item = mockk<MessageWithRelations>()
        every { item.message } returns message
        return item
    }

    @Test
    fun markReadMovesTheReadMarkerWithReceiptsAndDismisses() = runTest {
        val last = PlatformFixtures.id(9)
        coEvery { chats.get(chatA) } returns chat(chatA, unread = 2, last = last)
        every { messageDao.observeLatest(chatA, 2) } returns flowOf(listOf(incoming(8, "bob"), incoming(9, "bob")))
        post(chatA)
        val actions = NotificationActions(
            context, chats, messageDao, chatRepository, messageRepository, dispatchers(StandardTestDispatcher(testScheduler)), notifier,
        )

        actions.markRead(chatA)

        coVerify { chatRepository.markRead(chatA, last, mapOf("bob" to listOf(PlatformFixtures.id(8), PlatformFixtures.id(9)))) }
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun anInlineReplyIsSentThroughTheOutboxThenTheChatIsRead() = runTest {
        coEvery { chats.get(chatA) } returns chat(chatA, unread = 0)
        coEvery { messageRepository.send(chatA, any(), any()) } returns SendResult(PlatformFixtures.id(10))
        coEvery { messageDao.get(PlatformFixtures.id(10)) } returns null
        val actions = NotificationActions(
            context, chats, messageDao, chatRepository, messageRepository, dispatchers(StandardTestDispatcher(testScheduler)), notifier,
        )

        actions.reply(chatA, "  on my way  ")

        coVerify { messageRepository.send(chatA, OutgoingContent.Text("on my way"), any()) }
        coVerify { chatRepository.markRead(chatA, null, emptyMap()) }
    }

    @Test
    fun aRefusedReplyKeepsTheNotification() = runTest {
        val refused = PlatformFixtures.id(10)
        val message = mockk<MessageEntity> { every { status } returns MessageStatus.FAILED }
        coEvery { messageRepository.send(chatA, any(), any()) } returns SendResult(refused)
        coEvery { messageDao.get(refused) } returns message
        post(chatA)
        val actions = NotificationActions(
            context, chats, messageDao, chatRepository, messageRepository,
            dispatchers(StandardTestDispatcher(testScheduler)), notifier,
        )

        actions.reply(chatA, "hello")

        coVerify { notifier.onMessagesChanged(listOf(refused)) }
        coVerify(exactly = 0) { chatRepository.markRead(any(), any(), any()) }
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aReadFromAnotherDeviceDismissesOnlyThatChatsNotification() = runTest {
        post(chatA)
        post(chatB)
        coEvery { chats.get(chatA) } returns chat(chatA, unread = 0)
        coEvery { chats.get(chatB) } returns chat(chatB, unread = 1)
        val reconciler = NotificationReadReconciler(context, chats, dispatchers(StandardTestDispatcher(testScheduler)))

        // chat B's row is still unread; chat A was read elsewhere.
        reconciler.reconcile(setOf(chatB.value))

        assertEquals(listOf(chatB.value), manager.activeNotifications.map { it.tag })
    }

    @Test
    fun aNotificationPostedAfterAnOlderEmissionSurvives() = runTest {
        post(chatA)
        // The flow emission predates the new message, but the database already counts it as unread.
        coEvery { chats.get(chatA) } returns chat(chatA, unread = 1)
        val reconciler = NotificationReadReconciler(context, chats, dispatchers(StandardTestDispatcher(testScheduler)))

        reconciler.reconcile(emptySet())

        assertEquals(listOf(chatA.value), manager.activeNotifications.map { it.tag })
    }
}
