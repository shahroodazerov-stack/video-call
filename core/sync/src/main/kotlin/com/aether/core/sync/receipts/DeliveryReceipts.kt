package com.aether.core.sync.receipts

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.MessageDao
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor

/**
 * Tells senders their messages arrived on this device (the second tick). The receipts are outbox rows, written after
 * the messages are stored and before the relay may forget the envelopes: a crash in between redelivers the envelopes,
 * and the receipts are queued then.
 */
class DeliveryReceipts(private val messages: MessageDao, private val outbox: OutboxProcessor) {
    /**
     * Only what became a message of its sender is confirmed; reactions, edits, keys and account state have no ticks, and
     * a blocked sender, whose message is never stored, learns nothing.
     */
    suspend fun confirm(items: List<Opened.Decrypted>) {
        val senders = HashMap<Ulid, String>()
        items.forEach { item -> idOf(item)?.let { senders[it] = item.senderUser } }
        senders.keys.chunked(QUERY_IDS).flatMap { messages.receivedAmong(it) }
            .filter { senders[it.id] == it.senderUserId }
            .groupBy { it.chatId to it.senderUserId }
            .forEach { (route, received) ->
                val (chatId, sender) = route
                val senderId = Ulid.parseOrNull(sender) ?: return@forEach
                outbox.enqueueReceipt(AckBatch.Kind.DELIVERED, chatId, senderId, received.map { it.id })
            }
    }

    private fun idOf(item: Opened.Decrypted): Ulid? = runCatching { item.envelope.id.toUlidOrNull() }.getOrNull()

    private companion object {
        /** SQLite allows 999 bound values on older Android versions. */
        const val QUERY_IDS = 500
    }
}
