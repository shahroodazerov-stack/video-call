package com.aether.core.sync.recovery

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageType
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.sync.chat.MessageDispatcher
import com.aether.core.sync.engine.ServerAckSink
import com.aether.core.sync.fanout.SenderKeyDistributor
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.EnvelopeBurst
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.prekey.SessionBootstrapper
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Answers devices that could not decrypt what this one sent ([MissingMessages] asks): the session with that device is
 * replaced, and the messages go out again to it alone, naming the envelope they stand in for. Only someone a message
 * was sent to gets it, and each one at most [MAX_REPEATS] times, so two devices can never keep each other busy.
 */
@Suppress("LongParameterList")
class MessageResender(
    private val messages: MessageDao,
    private val chats: ChatDao,
    private val groups: GroupDao,
    private val users: UserDao,
    private val devices: DeviceDao,
    private val dispatcher: MessageDispatcher,
    private val outbox: OutboxProcessor,
    private val sessions: SessionBootstrapper,
    private val senderKeys: SenderKeyDistributor,
    private val credentials: DeviceCredentials,
    private val acks: ServerAckSink,
    private val dispatchers: AetherDispatchers,
) {
    private data class Served(val envelope: Ulid, val device: DeviceAddress)

    private val requests = Channel<ServerFrame>(Channel.UNLIMITED)
    private val served = Recent<Served, Int>()

    /** Envelopes this class sent, by the one they replace: a repeat that is lost as well counts for the original. */
    private val standsFor = Recent<Ulid, Ulid>()

    /** Queues a `RESEND` receipt; it is acknowledged once its answer is in the outbox. */
    fun submit(frame: ServerFrame) {
        requests.trySend(frame)
    }

    fun start(scope: CoroutineScope): Job = scope.launch {
        for (frame in requests) answer(frame)
    }

    private suspend fun answer(frame: ServerFrame) {
        repeat(ATTEMPTS) { attempt ->
            try {
                process(frame)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // After the last attempt it stays unacknowledged, and comes again on the next connection.
                SafeLogger.w(TAG, e) { "resend request not answered" }
                delay(RETRY_PAUSE_MS shl attempt)
            }
        }
    }

    /** @throws IOException when the requester's prekeys could not be fetched. */
    suspend fun process(frame: ServerFrame) {
        withContext(dispatchers.io) { serve(frame.ack) }
        if (!frame.mailboxId.isEmpty) acks.acknowledge(listOf(frame.mailboxId))
    }

    private suspend fun serve(ack: AckBatch) {
        val requester = runCatching { ack.senderUser.toUlidOrNull()?.toString() }.getOrNull() ?: return
        // Our own devices see each other's requests; they are not meant for us.
        if (requester == credentials.userId().toString() || ack.senderDevice !in 1..ProtocolAddress.MAX_DEVICE_ID) return
        val device = DeviceAddress(requester, ack.senderDevice)
        if (!isKnown(device)) {
            // Linked since we last looked its account up.
            sessions.establish(listOf(DeviceAddress(requester, DeviceAddress.ALL_DEVICES)))
            if (!isKnown(device)) return
        }
        val ids = runCatching { WireIds.unpackIds(ack.messageIds) }.getOrNull()?.distinct()?.take(MAX_IDS) ?: return
        val group = runCatching { ack.chatId.toUlidOrNull() }.getOrNull()?.let { groups.get(it) }
        if (group == null) serveDirect(device, ids) else serveGroup(device, group, ids)
    }

    private suspend fun isKnown(device: DeviceAddress) = devices.activeDevices(device.userId).any { it.deviceId == device.deviceId }

    private suspend fun serveDirect(device: DeviceAddress, ids: List<Ulid>) {
        if (users.get(device.userId)?.isBlocked == true) return
        val chat = chats.findDirectChat(device.userId)?.id
        for (asked in ids) {
            val original = claim(asked, device) ?: continue
            if (!sessions.refresh(device)) return
            val found = chat?.let { find(it, original) }.orEmpty()
            // What was sent by another device of ours is that device's to repeat.
            if (found.isNotEmpty() && found.none { isOurs(it) }) continue
            // Something other than a message, or one deleted since: there is nothing more to wait for.
            if (!resend(device, original, asked, found, groupId = null)) release(device, original, asked, groupId = null)
        }
    }

    private suspend fun serveGroup(device: DeviceAddress, group: GroupEntity, ids: List<Ulid>) {
        val member = groups.member(group.id, device.userId)?.takeIf { it.status == MemberStatus.ACTIVE } ?: return
        for (asked in ids) {
            if (asked == group.id) {
                if (sessions.refresh(device)) senderKeys.shareAgain(group.id, ProtocolAddress(device.userId, device.deviceId))
                continue
            }
            val sent = find(group.chatId, standsFor[asked] ?: asked)
            val found = sent.filter { isOurs(it) && member.joinedAt <= it.timestamp }
            if (sent.isNotEmpty() && found.isEmpty()) continue
            val original = claim(asked, device) ?: continue
            // Where envelopes hide their author every member is asked, so an unknown id is usually someone else's and
            // our session is fine: it is only replaced when the answer to an earlier request got lost as well.
            if ((found.isNotEmpty() || asked != original) && !sessions.refresh(device)) return
            if (found.isNotEmpty()) senderKeys.shareAgain(group.id, ProtocolAddress(device.userId, device.deviceId))
            if (!resend(device, original, asked, found, group.id)) release(device, original, asked, group.id)
        }
    }

    /** The first envelope [asked] stands for, or null once it was repeated to [device] often enough. */
    private fun claim(asked: Ulid, device: DeviceAddress): Ulid? {
        val original = standsFor[asked] ?: asked
        val key = Served(original, device)
        val times = served[key] ?: 0
        if (times >= MAX_REPEATS) return null
        served[key] = times + 1
        return original
    }

    /** The messages that travelled in [envelope]: the one with its id, or the burst whose id it is. */
    private suspend fun find(chatId: Ulid, envelope: Ulid): List<MessageEntity> {
        messages.get(envelope)?.let { return listOf(it).filter { row -> row.isMessageOf(chatId) } }
        val from = Ulid.fromBytes(envelope.toBytes().copyOf(TIME_BYTES).copyOf(Ulid.BYTES))
        val candidates = messages.sentFrom(chatId, from, 2 * EnvelopeBurst.MAX_ITEMS)
        // The first member shares the burst's timestamp; the members are consecutive.
        for (start in candidates.indices.takeWhile { candidates[it].timestampMillis == envelope.timestampMillis }) {
            for (size in 2..minOf(EnvelopeBurst.MAX_ITEMS, candidates.size - start)) {
                val members = candidates.subList(start, start + size)
                if (EnvelopeBurst.burstId(members) == envelope) return members.mapNotNull { messages.get(it) }
            }
        }
        return emptyList()
    }

    private fun MessageEntity.isMessageOf(chatId: Ulid) = isOutgoing && this.chatId == chatId && type != MessageType.SYSTEM

    private suspend fun isOurs(message: MessageEntity): Boolean =
        message.senderDeviceId == null || message.senderDeviceId == credentials.deviceId()

    /** Sends [found] again to [device]; false when nothing of it can be sent any more. */
    private suspend fun resend(
        device: DeviceAddress,
        original: Ulid,
        asked: Ulid,
        found: List<MessageEntity>,
        groupId: Ulid?,
    ): Boolean {
        val items = found.mapNotNull { message -> dispatcher.contentOf(message.id)?.let { EnvelopeBurst.Item(message.id, it) } }
        if (items.isEmpty()) return false
        // The first one takes the notice's place. Appending a field to an encoded message sets it.
        val marked = items.mapIndexed { i, item ->
            if (i == 0) EnvelopeBurst.Item(item.id, item.content + stamp(original)) else item
        }
        val flags = if (found.all { it.isSilent }) EncryptedMessage.Flag.SILENT_VALUE else 0
        batches(marked).forEach { enqueue(device, original, asked, EnvelopeBurst.encode(it), groupId, flags) }
        SafeLogger.i(TAG) { "sent ${items.size} message(s) again" }
        return true
    }

    private fun batches(items: List<EnvelopeBurst.Item>): List<List<EnvelopeBurst.Item>> {
        val batches = mutableListOf(mutableListOf<EnvelopeBurst.Item>())
        items.forEach { item ->
            val size = EnvelopeBurst.encodedSize(batches.last().map { it.content } + item.content)
            if (batches.last().isNotEmpty() && size > EnvelopeBurst.MAX_BYTES) batches += mutableListOf<EnvelopeBurst.Item>()
            batches.last() += item
        }
        return batches
    }

    private suspend fun release(device: DeviceAddress, original: Ulid, asked: Ulid, groupId: Ulid?) =
        enqueue(device, original, asked, stamp(original), groupId, EncryptedMessage.Flag.SILENT_VALUE)

    private fun stamp(original: Ulid): ByteArray = Content.newBuilder().setResendOf(original.toByteString()).build().toByteArray()

    private suspend fun enqueue(device: DeviceAddress, original: Ulid, asked: Ulid, content: ByteArray, groupId: Ulid?, flags: Int) {
        val row = outbox.newResend(device.userId, device.deviceId, content, groupId, flags)
        standsFor[row.id] = original
        if (outbox.enqueue(row)) SafeLogger.d(TAG) { "answered request for $asked" }
    }

    /** The last [CAPACITY] entries. */
    private class Recent<K, V> {
        private val map = object : LinkedHashMap<K, V>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>) = size > CAPACITY
        }

        operator fun get(key: K): V? = synchronized(map) { map[key] }

        operator fun set(key: K, value: V) = synchronized(map) { map[key] = value }
    }

    private companion object {
        const val TAG = "Resend"
        const val MAX_IDS = 64
        const val MAX_REPEATS = 3
        const val CAPACITY = 4_096
        const val TIME_BYTES = 6
        const val ATTEMPTS = 4
        const val RETRY_PAUSE_MS = 5_000L
    }
}
