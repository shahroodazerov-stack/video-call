package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch

/** Short-lived memory of relay-accepted READs only. No peer delivery or UI state is inferred here. */
internal class RecentReadReceipts(private val clock: Clock) {
    private data class Key(val chat: Ulid, val sender: Ulid, val message: Ulid)

    private class Entry(val acceptedAt: Long, var lastSeen: Long = acceptedAt)

    private val accepted = LinkedHashMap<Key, Entry>()

    @Synchronized
    fun record(ack: AckBatch) {
        if (ack.kind != AckBatch.Kind.READ) return
        val chat = ack.chatId.toUlidOrNull() ?: return
        val sender = ack.senderUser.toUlidOrNull() ?: return
        val now = clock.monotonicNanos()
        for (id in WireIds.unpackIds(ack.messageIds)) {
            val key = Key(chat, sender, id)
            accepted.remove(key)
            accepted[key] = Entry(now)
            if (accepted.size > MAX_RECEIPTS) accepted.remove(accepted.keys.first())
        }
    }

    @Synchronized
    fun remaining(chat: Ulid, sender: Ulid, ids: List<Ulid>): List<Ulid> {
        val now = clock.monotonicNanos()
        return ids.filter { id ->
            val seen = accepted[Key(chat, sender, id)]
            if (
                seen == null ||
                now - seen.lastSeen !in 0L until WINDOW_NANOS ||
                now - seen.acceptedAt !in 0L until MAX_AGE_NANOS
            ) {
                true
            } else {
                // An open conversation repeatedly supplies overlapping read ranges.
                // Remember the overlap while active, bounded even if it never goes idle.
                seen.lastSeen = now
                false
            }
        }
    }

    private companion object {
        const val MAX_RECEIPTS = 256
        const val MAX_AGE_NANOS = 3_600_000_000_000L
        const val WINDOW_NANOS = 300_000_000_000L
    }
}
