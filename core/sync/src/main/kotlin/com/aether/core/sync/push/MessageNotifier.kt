package com.aether.core.sync.push

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.Content
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.inbound.Opened
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A newly stored incoming message, as much as a notification needs (content is read from the database). */
data class IncomingMessage(val messageId: Ulid, val senderUserId: String, val groupId: Ulid?, val silent: Boolean)

/** Posts local notifications; implemented by the notifications feature (channels, grouping, privacy settings). */
fun interface MessageNotifier {
    suspend fun onNewMessages(messages: List<IncomingMessage>)

    /** [targets] were edited or deleted for everyone: what is already on screen must not keep the old text. */
    suspend fun onMessagesChanged(targets: List<Ulid>) = Unit
}

/** Feeds every committed batch's new messages (not reactions/edits) to the [MessageNotifier]. */
class NotificationDispatcher(private val engine: SyncEngine, private val notifier: MessageNotifier) {
    // Subscribed before this returns: the stream does not replay, so a later subscription could miss the first batch.
    fun start(scope: CoroutineScope): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        engine.applied.collect { batch ->
            val messages = batch.mapNotNull { it.toIncoming() }
            val changed = batch.mapNotNull { it.changedTarget() }
            try {
                if (messages.isNotEmpty()) notifier.onNewMessages(messages)
                if (changed.isNotEmpty()) notifier.onMessagesChanged(changed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A notification that cannot be posted must not stop notifications for every later message.
                SafeLogger.w(TAG, e) { "could not notify ${messages.size} messages" }
            }
        }
    }

    private fun Opened.Decrypted.toIncoming(): IncomingMessage? {
        val c = content
        if (c.isOperation() || c.hasSelfSync()) return null
        val id = runCatching { envelope.id.toUlidOrNull() }.getOrNull() ?: return null
        val group = runCatching { envelope.groupId.toUlidOrNull() }.getOrNull()
        return IncomingMessage(id, senderUser, group, silent = c.flags and SILENT_FLAG != 0)
    }

    private fun Opened.Decrypted.changedTarget(): Ulid? = runCatching {
        when {
            content.hasRevoke() -> content.revoke.targetId.toUlidOrNull()
            content.hasEdit() -> content.edit.targetId.toUlidOrNull()
            else -> null
        }
    }.getOrNull()

    private fun Content.isOperation(): Boolean =
        hasReaction() || hasEdit() || hasRevoke() || hasPollVote() || hasChecklist() || hasPin() || hasDisappearingTimer()

    private companion object {
        /** `Content.Flag.SILENT_CONTENT`. */
        const val SILENT_FLAG = 8
        const val TAG = "Notify"
    }
}
