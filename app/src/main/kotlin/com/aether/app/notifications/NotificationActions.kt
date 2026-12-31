package com.aether.app.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import com.aether.app.di.ApplicationScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.model.MessageStatus
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.push.MessageNotifier
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Phase 179 — what the notification's Reply and Mark-as-read actions do (phone shade, lock screen and Wear OS
 * watches alike). Both are ordinary repository writes: a reply is queued in the outbox like a composer send, and
 * marking read moves the read marker (mirrored to linked devices) and sends the read receipts privacy allows.
 */
@Singleton
class NotificationActions @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chats: ChatDao,
    private val messages: MessageDao,
    private val chatRepository: ChatRepository,
    private val messageRepository: MessageRepository,
    private val dispatchers: AetherDispatchers,
    private val notifier: MessageNotifier,
) {
    /** Sends [text] to [chatId], then marks the chat read (replying means the user has seen it). */
    suspend fun reply(chatId: Ulid, text: String) {
        val body = text.trim().take(MAX_REPLY)
        if (body.isEmpty()) return
        val sent = messageRepository.send(chatId, OutgoingContent.Text(body))
        val refused = withContext(dispatchers.io) { messages.get(sent.messageId)?.status } == MessageStatus.FAILED
        if (refused) {
            // Only admins may post here, or the person is blocked: dismissing would look like it was sent.
            notifier.onMessagesChanged(listOf(sent.messageId))
        } else {
            markRead(chatId)
        }
    }

    /** Marks everything in [chatId] read and dismisses its notification. */
    suspend fun markRead(chatId: Ulid) {
        val chat = withContext(dispatchers.io) { chats.get(chatId) } ?: return dismiss(chatId)
        val incoming = if (chat.unreadCount == 0) {
            emptyMap()
        } else {
            withContext(dispatchers.io) { messages.observeLatest(chatId, chat.unreadCount).first() }
                .filter { !it.message.isOutgoing && it.message.senderUserId != null }
                .groupBy({ requireNotNull(it.message.senderUserId) }, { it.message.id })
        }
        chatRepository.markRead(chatId, chat.lastMessageId, incoming)
        dismiss(chatId)
    }

    fun dismiss(chatId: Ulid) {
        NotificationManagerCompat.from(context).cancel(chatId.value, AndroidMessageNotifier.NOTIFICATION_ID)
    }

    companion object {
        const val ACTION_REPLY = "com.aether.action.NOTIFICATION_REPLY"
        const val ACTION_MARK_READ = "com.aether.action.NOTIFICATION_MARK_READ"
        const val EXTRA_CHAT_ID = "com.aether.extra.NOTIFICATION_CHAT_ID"
        const val KEY_REPLY_TEXT = "com.aether.remote_input.REPLY"
        private const val MAX_REPLY = 4_096
    }
}

/** Receives notification actions; the work outlives [onReceive] through [goAsync] on the application scope. */
@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {
    @Inject
    lateinit var actions: NotificationActions

    @Inject
    @ApplicationScope
    lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val chatId = intent.getStringExtra(NotificationActions.EXTRA_CHAT_ID)?.let(Ulid::parseOrNull) ?: return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(NotificationActions.KEY_REPLY_TEXT)?.toString()
        val pending = goAsync()
        scope.launch {
            try {
                when (intent.action) {
                    NotificationActions.ACTION_REPLY -> if (reply != null) actions.reply(chatId, reply) else actions.markRead(chatId)
                    NotificationActions.ACTION_MARK_READ -> actions.markRead(chatId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A storage failure (full disk) or a refused send must not crash the process from a notification tap:
                // the notification stays, so the user can open the chat and try again.
                SafeLogger.w(TAG, e) { "notification action failed" }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "NotificationAction"
    }
}
