package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch

/** Short-lived memory of relay-accepted READs only. No peer delivery or UI state is inferred here. */
internal class RecentReadReceipts(private val clock: Clock) {
    private data class Key(val chat: Ulid, val sender: Ulid, val message: Ulid)

    private val accepted = LinkedHashMap<Key, Long>()

    @Synchronized
    fun record(ack: AckBatch) {
        if (ack.kind != AckBatch.Kind.READ) return
        val chat = ack.chatId.toUlidOrNull() ?: return
        val sender = ack.senderUser.toUlidOrNull() ?: return
        val now = clock.monotonicNanos()
        for (id in WireIds.unpackIds(ack.messageIds)) {
            val key = Key(chat, sender, id)
            accepted.remove(key)
            accepted[key] = now
            if (accepted.size > MAX_RECEIPTS) accepted.remove(accepted.keys.first())
        }
    }

    @Synchronized
    fun remaining(chat: Ulid, sender: Ulid, ids: List<Ulid>): List<Ulid> {
        val now = clock.monotonicNanos()
        return ids.filter { id ->
            val seen = accepted[Key(chat, sender, id)]
            seen == null || now - seen !in 0L until WINDOW_NANOS
        }
    }

    private companion object {
        const val MAX_RECEIPTS = 256
        const val WINDOW_NANOS = 300_000_000_000L
    }
}
