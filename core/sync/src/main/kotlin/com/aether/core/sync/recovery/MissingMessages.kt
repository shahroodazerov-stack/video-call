package com.aether.core.sync.recovery

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.chat.SystemNotices
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor
import com.google.protobuf.ByteString
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What this device does about an envelope it cannot decrypt: it asks the author to send it again under a fresh session
 * ([MessageResender] answers on the other side), and shows in the chat that a message is on its way. The request and
 * the notice are written with the batch, before the envelope is acknowledged.
 */
class MissingMessages(
    private val messages: MessageDao,
    private val chats: ChatDao,
    private val groups: GroupDao,
    private val users: UserDao,
    private val outbox: OutboxProcessor,
    private val selfUserId: suspend () -> String,
    private val clock: Clock,
) {
    /** [chat] is null for a 1:1 chat, whose id only this device knows. */
    private data class Route(val author: Ulid, val chat: Ulid?)

    private val resetAskedAt = ConcurrentHashMap<ProtocolAddress, Long>()

    suspend fun request(items: List<Opened.Failed>, at: Instant) {
        val self = selfUserId()
        val asks = LinkedHashMap<Route, MutableList<Ulid>>()
        items.filter { it.resend }.forEach { collect(it, self, at, asks) }
        asks.forEach { (route, ids) ->
            ids.distinct().chunked(MAX_IDS).forEach {
                outbox.enqueueReceipt(AckBatch.Kind.RESEND, route.chat ?: it.first(), route.author, it)
            }
        }
    }

    private suspend fun collect(item: Opened.Failed, self: String, at: Instant, asks: MutableMap<Route, MutableList<Ulid>>) {
        val id = item.envelope.id.ulid() ?: return
        val group = item.envelope.groupId.ulid()
        val isKey = item.envelope.type == EncryptedMessage.Type.SENDER_KEY_DISTRIBUTION
        if (if (isKey) group == null else messages.get(id) != null) return
        authors(item, group, self).forEach { author ->
            asks.getOrPut(Route(Ulid.parse(author), group)) { mutableListOf() } += if (isKey) checkNotNull(group) else id
        }
        val author = item.author?.name?.takeIf { it != self }
        if (author != null && !isKey) announce(item.envelope, id, group, author, at)
    }

    /** A call signal from [author] could not be read: nothing is sent again, but the next call must work. */
    suspend fun resetSession(author: ProtocolAddress, callId: Ulid) {
        val user = Ulid.parseOrNull(author.name) ?: return
        val now = clock.nowMillis()
        val last = resetAskedAt[author]
        if (last != null && now - last < RESET_INTERVAL_MS || users.get(author.name)?.isBlocked == true) return
        resetAskedAt[author] = now
        outbox.enqueueReceipt(AckBatch.Kind.RESEND, callId, user, listOf(callId))
    }

    /** Whom to ask: the author, or in a small group whose envelopes hide it, every member. */
    private suspend fun authors(item: Opened.Failed, group: Ulid?, self: String): List<String> {
        val author = item.author?.name
        if (author != null) return listOf(author).filter { it != self && (group != null || users.get(it)?.isBlocked != true) }
        val members = group?.let { groups.activeMembers(it) }.orEmpty().map { it.userId }.filter { it != self }
        return if (members.size <= MAX_ASKED) members else emptyList()
    }

    private suspend fun announce(envelope: EncryptedMessage, id: Ulid, group: Ulid?, author: String, at: Instant) {
        if (envelope.flags and EncryptedMessage.Flag.SILENT_VALUE != 0) return
        if (group == null && users.get(author)?.isBlocked == true) return
        val chat = (if (group != null) chats.get(group) else chats.findDirectChat(author)) ?: return
        val sentAt = envelope.serverTs.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: at
        SystemNotices.record(messages, SystemNotices.Notice(id, chat.id, author, own = false, at = sentAt), SystemEvent.MESSAGE_PENDING)
    }

    private fun ByteString.ulid(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()

    private companion object {
        const val MAX_IDS = 64
        const val MAX_ASKED = 32
        const val RESET_INTERVAL_MS = 60_000L
    }
}
