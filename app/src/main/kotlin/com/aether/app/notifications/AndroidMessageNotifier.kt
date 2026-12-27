package com.aether.app.notifications

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.aether.app.MainActivity
import com.aether.app.R
import com.aether.app.platform.shortcuts.ConversationShortcuts
import com.aether.app.platform.shortcuts.ShortcutChat
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.prefs.NotificationPreferences
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.chat.MessageText
import com.aether.core.sync.push.IncomingMessage
import com.aether.core.sync.push.MessageNotifier
import com.aether.core.sync.push.VisibleChat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Posts one MessagingStyle notification per chat for newly committed incoming messages. Plaintext only ever comes
 * from the local (SQLCipher) database; the push payload itself never carries content. Honors per-chat mute with the
 * mention override, the lock-screen privacy level and the per-chat/global channels of Notification Studio.
 *
 * Phase 179: every notification is a conversation notification (backed by the chat's long-lived shortcut) with
 * inline Reply (RemoteInput, smart replies allowed) and Mark-as-read actions that also appear on Wear OS watches;
 * both run through [NotificationActions].
 */
@Singleton
class AndroidMessageNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val messages: MessageDao,
    private val chats: ChatDao,
    private val preferences: NotificationPreferencesRepository,
    private val accounts: AccountStore,
    private val clock: Clock,
    private val shortcuts: ConversationShortcuts,
    private val visibleChat: VisibleChat,
    private val sound: InAppSound,
) : MessageNotifier {
    private val manager = NotificationManagerCompat.from(context)

    override suspend fun onNewMessages(messages: List<IncomingMessage>) {
        val postable = canPost()
        val prefs = preferences.preferences.first()
        val self = (accounts.state.value as? AccountState.Registered)?.userId?.toString()
        val now = Instant.ofEpochMilli(clock.nowMillis())
        messages.filterNot { it.silent }
            .mapNotNull { this.messages.getWithRelations(it.messageId) }
            .filterNot { it.message.isOutgoing || it.message.isRevoked }
            .groupBy { it.message.chatId }
            .forEach { (chatId, items) ->
                val chat = chats.get(chatId) ?: return@forEach
                if (chatId == visibleChat.chatId) {
                    // The user is reading this chat right now: no notification, at most a quiet tick.
                    if (prefs.inAppSounds && NotificationPolicy.shouldNotify(chat.mutedUntil, now, chat.muteMentionsOverride, false)) {
                        sound.incomingMessage()
                    }
                    return@forEach
                }
                if (!postable) return@forEach
                val addressed = items.any { item ->
                    item.message.mentionsEveryone || item.mentions.any { it.userId == self } ||
                        (item.replyTo?.isOutgoing == true)
                }
                if (!NotificationPolicy.shouldNotify(chat.mutedUntil, now, chat.muteMentionsOverride, addressed)) return@forEach
                if (chat.isLocked) {
                    // A vault chat must not exist anywhere outside the vault: no name, text, shortcut or chat link.
                    postHidden(prefs.channelFor("", isGroup = false))
                    return@forEach
                }
                show(chat, items, prefs, quiet = false)
            }
    }

    /** Rebuilds the notifications already showing a chat whose message was edited or deleted for everyone. */
    override suspend fun onMessagesChanged(targets: List<Ulid>) {
        if (!canPost()) return
        val showing = shownChats()
        if (showing.isEmpty()) return
        val prefs = preferences.preferences.first()
        targets.mapNotNull { messages.getWithRelations(it)?.message?.chatId }.distinct()
            .filter { it.value in showing }
            .forEach { chatId ->
                val chat = chats.get(chatId)
                if (chat == null || chat.isLocked || !show(chat, emptyList(), prefs, quiet = true)) {
                    manager.cancel(chatId.value, NOTIFICATION_ID)
                }
            }
    }

    private fun shownChats(): Set<String> = try {
        manager.activeNotifications.filter { it.id == NOTIFICATION_ID }.mapNotNullTo(HashSet()) { it.tag }
    } catch (e: SecurityException) {
        SafeLogger.w(TAG, e) { "active notifications unavailable" }
        emptySet()
    }

    /**
     * Posts [chat]'s notification with its latest unread messages, so a later message adds to the conversation rather
     * than replacing what was there. Returns false when there is nothing left to show.
     */
    private suspend fun show(
        chat: ChatEntity,
        arrived: List<MessageWithRelations>,
        prefs: NotificationPreferences,
        quiet: Boolean,
    ): Boolean {
        val chatId = chat.id
        val unread = chat.unreadCount
        val earlier = if (unread > 0) messages.lastReceived(chatId, unread.coerceAtMost(MAX_LINES)) else emptyList()
        val known = arrived.mapTo(HashSet()) { it.message.id }
        val items = (arrived + earlier.filterNot { it.id in known }.mapNotNull { messages.getWithRelations(it.id) })
            .filterNot { it.message.isOutgoing || it.message.isRevoked }
            .sortedBy { it.message.timestamp }
            .takeLast(MAX_LINES)
        if (items.isEmpty()) return false
        val isGroup = chat.type != ChatType.DIRECT && chat.type != ChatType.NOTE_TO_SELF
        val detail = NotificationPolicy.detail(prefs.lockScreenPrivacy)
        val chatTitle = chat.title ?: items.first().sender?.displayName ?: context.getString(R.string.notification_unknown_sender)
        val me = Person.Builder().setName(context.getString(R.string.notification_you)).build()
        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle(if (isGroup) chatTitle else null)
            .setGroupConversation(isGroup)
        items.forEach { item ->
            val sender = Person.Builder()
                .setName(item.sender?.displayName ?: context.getString(R.string.notification_unknown_sender))
                .setKey(item.message.senderUserId)
                .build()
            val text = when (detail) {
                NotificationPolicy.Detail.NAME_AND_MESSAGE ->
                    // What may be seen only once is never copied into the notification shade.
                    MessageText.of(item.message.type, item.message.body)
                        ?.takeIf { it.isNotBlank() && !item.message.isViewOnce }
                        ?: placeholderText(NotificationPolicy.placeholderFor(item.message.type))
                NotificationPolicy.Detail.NAME_ONLY, NotificationPolicy.Detail.NOTHING ->
                    context.getString(R.string.notification_new_message)
            }
            style.addMessage(text, item.message.timestamp.toEpochMilli(), sender)
        }
        shortcuts.ensure(ShortcutChat(chatId.value, chatTitle, chat.peerUserId, isGroup))
        post(chatId, prefs.channelFor(chatId.value, isGroup), style, detail, maxOf(unread, items.size), quiet)
        return true
    }

    private fun post(
        chatId: Ulid,
        channel: String,
        style: NotificationCompat.MessagingStyle,
        detail: NotificationPolicy.Detail,
        count: Int,
        quiet: Boolean,
    ) {
        val open = PendingIntent.getActivity(
            context,
            chatId.hashCode(),
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_CHAT)
                .putExtra(MainActivity.EXTRA_CHAT_ID, chatId.value),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val publicVersion = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.resources.getQuantityString(R.plurals.notification_new_messages, count, count))
            .build()
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setShortcutId(chatId.value)
            .setNumber(count)
            .setOnlyAlertOnce(quiet)
            .setPublicVersion(publicVersion)
            .setVisibility(visibilityFor(detail))
        val reply = replyAction(chatId)
        val markRead = markReadAction(chatId)
        builder.addAction(reply)
            .addAction(markRead)
            .extend(NotificationCompat.WearableExtender().addAction(reply).addAction(markRead))
        try {
            manager.notify(chatId.value, NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "notification permission revoked while posting" }
        }
    }

    /**
     * One shared, content-free notification for every vault chat (its own id, so the read reconciler that clears
     * per-chat notifications never touches it). Tapping it opens the app, not the chat.
     */
    private fun postHidden(channel: String) {
        val open = PendingIntent.getActivity(
            context,
            VAULT_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notification_new_message))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        try {
            manager.notify(VAULT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "notification permission revoked while posting" }
        }
    }

    /** Inline reply; the PendingIntent is mutable (RemoteInput fills it in) but explicit to our own receiver. */
    private fun replyAction(chatId: Ulid): NotificationCompat.Action {
        val input = RemoteInput.Builder(NotificationActions.KEY_REPLY_TEXT)
            .setLabel(context.getString(R.string.notification_reply_label))
            .build()
        val intent = PendingIntent.getBroadcast(
            context,
            requestCode(chatId, REQUEST_REPLY),
            actionIntent(NotificationActions.ACTION_REPLY, chatId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return NotificationCompat.Action.Builder(R.drawable.ic_notification_reply, context.getString(R.string.notification_reply), intent)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun markReadAction(chatId: Ulid): NotificationCompat.Action {
        val intent = PendingIntent.getBroadcast(
            context,
            requestCode(chatId, REQUEST_MARK_READ),
            actionIntent(NotificationActions.ACTION_MARK_READ, chatId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val label = context.getString(R.string.notification_mark_read)
        return NotificationCompat.Action.Builder(R.drawable.ic_notification_read, label, intent)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    private fun actionIntent(action: String, chatId: Ulid): Intent = Intent(context, NotificationActionReceiver::class.java)
        .setAction(action)
        .putExtra(NotificationActions.EXTRA_CHAT_ID, chatId.value)

    private fun requestCode(chatId: Ulid, kind: Int): Int = chatId.hashCode() * REQUEST_KINDS + kind

    private fun visibilityFor(detail: NotificationPolicy.Detail): Int = if (detail == NotificationPolicy.Detail.NOTHING) {
        NotificationCompat.VISIBILITY_SECRET
    } else {
        NotificationCompat.VISIBILITY_PRIVATE
    }

    private fun canPost(): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun placeholderText(placeholder: NotificationPolicy.Placeholder): String = context.getString(
        when (placeholder) {
            NotificationPolicy.Placeholder.MESSAGE -> R.string.notification_new_message
            NotificationPolicy.Placeholder.PHOTO -> R.string.notification_photo
            NotificationPolicy.Placeholder.VIDEO -> R.string.notification_video
            NotificationPolicy.Placeholder.VOICE -> R.string.notification_voice
            NotificationPolicy.Placeholder.VIDEO_MESSAGE -> R.string.notification_video_message
            NotificationPolicy.Placeholder.FILE -> R.string.notification_file
            NotificationPolicy.Placeholder.STICKER -> R.string.notification_sticker
            NotificationPolicy.Placeholder.GIF -> R.string.notification_gif
            NotificationPolicy.Placeholder.LOCATION -> R.string.notification_location
            NotificationPolicy.Placeholder.CONTACT -> R.string.notification_contact
            NotificationPolicy.Placeholder.POLL -> R.string.notification_poll
            NotificationPolicy.Placeholder.CHECKLIST -> R.string.notification_checklist
            NotificationPolicy.Placeholder.EVENT -> R.string.notification_event
        },
    )

    companion object {
        private const val TAG = "MessageNotifier"

        /** Message notifications are tagged with the chat id and share this id. */
        const val NOTIFICATION_ID = 1
        const val VAULT_NOTIFICATION_ID = 2
        private const val MAX_LINES = 8
        private const val REQUEST_KINDS = 3
        private const val REQUEST_REPLY = 1
        private const val REQUEST_MARK_READ = 2
    }
}
