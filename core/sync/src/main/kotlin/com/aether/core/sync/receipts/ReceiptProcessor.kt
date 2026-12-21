package com.aether.core.sync.receipts

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.ReadReceiptDao
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageStatus
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.sync.engine.ServerAckSink
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Applies the receipts peers send for our messages: per-recipient times (the "Message info" sheet) and the ticks. A
 * 1:1 message advances with its receipt; a group message once every member it was sent to has got that far.
 *
 * The relay stores receipts until they are acknowledged by [ServerFrame.getMailboxId], which happens after they are
 * written, so a tick survives a crash. A receipt only counts for a message of ours from someone it was sent to.
 */
class ReceiptProcessor(
    private val source: () -> ReceiveChannel<ServerFrame>,
    private val messages: MessageDao,
    private val receipts: ReadReceiptDao,
    private val chats: ChatDao,
    private val groups: GroupDao,
    private val selfUserId: suspend () -> String,
    /** Whether we tell others when we read: someone who does not is not told when others do (Settings → Privacy). */
    private val sharesReads: suspend () -> Boolean,
    private val transaction: DatabaseTransactionRunner,
    private val acks: ServerAckSink,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    /** Takes over the requests to send something again, which are answered (and acknowledged) at their own pace. */
    private val onResend: (ServerFrame) -> Unit = {},
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        val incoming = source()
        while (true) {
            val batch = ArrayList<ServerFrame>().apply { add(incoming.receive()) }
            while (batch.size < BATCH) batch += incoming.tryReceive().getOrNull() ?: break
            try {
                process(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not acknowledged, so the relay sends these again on the next connection.
                SafeLogger.e(TAG, e) { "receipts not stored" }
                delay(STORAGE_RETRY_PAUSE_MS)
            }
        }
    }

    suspend fun process(all: List<ServerFrame>) {
        val (resends, frames) = all.partition { it.hasAck() && it.ack.kind == AckBatch.Kind.RESEND }
        resends.forEach(onResend)
        if (frames.isEmpty()) return
        val reads = sharesReads()
        val self = selfUserId()
        withContext(dispatchers.io) {
            transaction { frames.filter { it.hasAck() }.forEach { apply(it.ack, self, reads) } }
        }
        val stored = frames.map { it.mailboxId }.filterNot { it.isEmpty }
        if (stored.isNotEmpty()) acks.acknowledge(stored)
    }

    private suspend fun apply(ack: AckBatch, self: String, sharesReads: Boolean) {
        val status = when (ack.kind) {
            AckBatch.Kind.DELIVERED -> MessageStatus.DELIVERED
            AckBatch.Kind.READ -> if (sharesReads) MessageStatus.READ else MessageStatus.DELIVERED
            AckBatch.Kind.PLAYED -> if (sharesReads) MessageStatus.PLAYED else MessageStatus.DELIVERED
            else -> return
        }
        val reader = runCatching { ack.senderUser.toUlidOrNull()?.toString() }.getOrNull() ?: return
        // What we read on another device of ours arrives through account sync.
        if (reader == self) return
        val ids = try {
            WireIds.unpackIds(ack.messageIds)
        } catch (e: IllegalArgumentException) {
            SafeLogger.w(TAG, e) { "malformed receipt dropped" }
            return
        }
        val at = Instant.ofEpochMilli(ack.ts.takeIf { it in 1..clock.nowMillis() } ?: clock.nowMillis())
        ids.forEach { id -> messages.get(id)?.takeIf { it.isOutgoing }?.let { applyTo(it, reader, status, at, self) } }
    }

    private suspend fun applyTo(message: MessageEntity, reader: String, status: MessageStatus, at: Instant, self: String) {
        val chat = chats.get(message.chatId) ?: return
        val group = if (chat.type == ChatType.DIRECT) null else groups.getByChat(chat.id) ?: return
        val recipient = if (group == null) {
            chat.peerUserId == reader
        } else {
            groups.member(group.id, reader)?.status == MemberStatus.ACTIVE
        }
        if (!recipient) return
        receipts.record(
            message.id,
            reader,
            deliveredAt = at,
            readAt = at.takeIf { status == MessageStatus.READ || status == MessageStatus.PLAYED },
            playedAt = at.takeIf { status == MessageStatus.PLAYED },
        )
        if (group == null) {
            messages.advanceDeliveryStatus(message.id, status)
            return
        }
        val progress = receipts.groupProgress(message.id, group.id, self, message.timestamp)
        val reached = when (progress.members) {
            0 -> return
            progress.played -> MessageStatus.PLAYED
            progress.read -> MessageStatus.READ
            progress.delivered -> MessageStatus.DELIVERED
            else -> return
        }
        messages.advanceDeliveryStatus(message.id, reached)
    }

    private companion object {
        const val TAG = "Receipts"
        const val BATCH = 100
        const val STORAGE_RETRY_PAUSE_MS = 5_000L
    }
}
