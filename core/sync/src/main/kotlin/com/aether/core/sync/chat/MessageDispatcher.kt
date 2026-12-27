package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.media.MediaRetention
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.relation.MessageBundle
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.crdt.HybridLogicalClock
import com.aether.core.sync.outbox.OutboxProcessor
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/**
 * Turns a stored outgoing message into its outbox row. Used for every send whose content could not be sealed at
 * compose time: scheduled sends (released by `ScheduledSendWorker`), media messages (released once every attachment is
 * uploaded) and forwarded copies. Rows are keyed by the message's own ULID, so a repeated dispatch is a no-op.
 */
@Singleton
class MessageDispatcher @Inject constructor(
    private val messages: MessageDao,
    private val chats: ChatDao,
    private val outbox: OutboxProcessor,
    private val addressing: ChatAddressing,
    private val transaction: DatabaseTransactionRunner,
    private val hlc: HybridLogicalClock,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    /**
     * The serialized `Content` of a message this account sent, as it stands now (edits included); null when there is
     * nothing to send any more (deleted, or its media never finished uploading).
     */
    suspend fun contentOf(messageId: Ulid): ByteArray? {
        val stored = withContext(dispatchers.io) { messages.getWithRelations(messageId) } ?: return null
        val message = stored.message
        if (!message.isOutgoing || message.isRevoked) return null
        if (stored.attachments.any { it.remoteId == null }) return null
        return contentOf(stored.toBundle(), stored.replyTo, stored.outgoingPoll())
    }

    private fun contentOf(bundle: MessageBundle, replyTo: MessageEntity?, poll: OutgoingPoll?): ByteArray = ChatContentCodec.message(
        message = bundle.message,
        replyTo = replyTo,
        attachments = bundle.attachments,
        location = bundle.location,
        contactCards = bundle.contactCards,
        poll = poll,
        mentions = bundle.mentions,
        linkPreview = bundle.linkPreview,
    )

    /** Builds the outbox row for an in-memory bundle (immediate sends insert it in the same transaction). */
    suspend fun entryFor(bundle: MessageBundle, replyTo: MessageEntity?, poll: OutgoingPoll?): OutboxEntity {
        val message = bundle.message
        val route = addressing.route(message.chatId)
        val content = contentOf(bundle, replyTo, poll)
        return outbox.newOperation(
            kind = OutboxKind.MESSAGE,
            chatId = message.chatId,
            targetMessageId = message.id,
            recipients = route.recipients,
            content = content,
            groupId = route.groupId,
            flags = if (message.isSilent) EncryptedMessage.Flag.SILENT_VALUE else 0,
            operationId = message.id,
        )
    }

    /** Queues a stored message (no-op when it is not an outgoing QUEUED message or already queued). */
    suspend fun dispatch(messageId: Ulid): Boolean {
        val stored = withContext(dispatchers.io) { messages.getWithRelations(messageId) } ?: return false
        val message = stored.message
        if (!message.isOutgoing || message.isRevoked || message.status != MessageStatus.QUEUED) return false
        if (message.scheduledAt != null) return false
        if (stored.attachments.any { it.remoteId == null }) return false
        if (withContext(dispatchers.io) { chats.get(message.chatId) }?.type == ChatType.BROADCAST) return broadcast(stored)
        val entry = entryFor(stored.toBundle(), stored.replyTo, stored.outgoingPoll())
        val queued = outbox.enqueue(entry)
        if (queued) SafeLogger.d(TAG) { "dispatched $messageId" }
        return queued
    }

    /** Sends [stored], written in a broadcast list, to each member's 1:1 chat. All of it is queued, or nothing is. */
    private suspend fun broadcast(stored: MessageWithRelations): Boolean = withContext(dispatchers.io) {
        val message = stored.message
        val copied = transaction {
            if (messages.advanceDeliveryStatus(message.id, MessageStatus.SENDING) == 0) return@transaction false
            val at = Instant.ofEpochMilli(clock.nowMillis())
            val copies = chats.broadcastMembers(message.chatId).map { user ->
                val chat = chats.getOrCreateDirectChat(user) {
                    ChatEntity(id = hlc.nextOperationId(), type = ChatType.DIRECT, peerUserId = user, createdAt = at, updatedAt = at)
                }
                copy(stored, chat.id, forwardCount = message.forwardCount, broadcastId = message.id)
            }
            if (copies.isEmpty()) messages.setStatus(message.id, MessageStatus.FAILED)
            copies.isNotEmpty()
        }
        if (copied) outbox.wake()
        copied
    }

    class Copy(val id: Ulid, val pendingUploads: List<Ulid>)

    /** Writes [original] as a new message of ours in [target] and queues it, unless its media must be uploaded again first. */
    suspend fun copy(original: MessageWithRelations, target: Ulid, forwardCount: Int, broadcastId: Ulid? = null): Copy =
        withContext(dispatchers.io) {
            val at = Instant.ofEpochMilli(clock.nowMillis())
            val chat = chats.get(target)
            val id = hlc.nextOperationId()
            val message = original.message.copy(
                localId = 0,
                id = id,
                chatId = target,
                senderUserId = addressing.selfUserId(),
                senderDeviceId = null,
                isOutgoing = true,
                status = MessageStatus.QUEUED,
                timestamp = at,
                serverTimestamp = null,
                receivedAt = null,
                replyToMessageId = null,
                threadRootId = null,
                threadReplyCount = 0,
                lastThreadReplyAt = null,
                forwardCount = forwardCount,
                editedAt = null,
                editVersion = 0,
                expireTimerSeconds = chat?.disappearingTimerSeconds,
                expiresAt = null,
                isSilent = false,
                scheduledAt = null,
                viewCount = 0,
                broadcastId = broadcastId,
                hlc = HybridLogicalClock.of(id),
            )
            val attachments = original.orderedAttachments.map { a ->
                // An upload near the end of its server retention would reach the recipient already gone: send the
                // local copy again instead (a fresh upload under a fresh key).
                val reupload = a.remoteId != null && !MediaRetention.isReusable(a.remoteId, at.toEpochMilli()) &&
                    a.localPath?.let { File(it).isFile } == true
                val remoteId = if (reupload) null else a.remoteId
                a.copy(
                    id = hlc.nextOperationId(),
                    messageId = id,
                    remoteId = remoteId,
                    mediaKey = if (reupload) null else a.mediaKey,
                    transferState = if (remoteId != null) TransferState.UPLOADED else TransferState.PENDING_UPLOAD,
                    transferredBytes = 0,
                    createdAt = at,
                    updatedAt = at,
                )
            }
            val bundle = MessageBundle(
                message = message,
                attachments = attachments,
                linkPreview = original.linkPreview?.copy(messageId = id),
                location = original.location?.copy(messageId = id, isLive = false, liveUntil = null, updatedAt = at),
                contactCards = original.contactCards.map { it.copy(messageId = id) },
            )
            val pending = attachments.filter { it.remoteId == null }
            val broadcast = chat?.type == ChatType.BROADCAST
            val entry = if (pending.isEmpty() && !broadcast) entryFor(bundle, null, null) else null
            transaction {
                if (entry != null) {
                    messages.insertOutgoing(bundle, entry)
                } else {
                    messages.insertBundle(bundle)
                    messages.updateChatSummary(target, id, at)
                    if (pending.isEmpty()) dispatch(id)
                }
            }
            Copy(id, pending.map { it.id })
        }

    private fun MessageWithRelations.toBundle() = MessageBundle(
        message = message,
        attachments = attachments,
        mentions = mentions,
        linkPreview = linkPreview,
        location = location,
        contactCards = contactCards,
    )

    private fun MessageWithRelations.outgoingPoll(): OutgoingPoll? = poll?.let {
        OutgoingPoll(
            pollId = it.poll.id,
            question = it.poll.question,
            options = it.orderedOptions.map { option -> option.text },
            multipleChoice = it.poll.isMultipleChoice,
            anonymous = it.poll.isAnonymous,
            closesAtMillis = it.poll.closesAt?.toEpochMilli(),
            correctOptionIndex = it.poll.correctOptionIndex,
            explanation = it.poll.explanation,
        )
    }

    private companion object {
        const val TAG = "MessageDispatcher"
    }
}

/**
 * Best-effort secure deletion of decrypted media: the file is overwritten with random bytes and synced before it is
 * unlinked, so plaintext does not linger in unallocated blocks of simple flash translation layers. Call it once the rows
 * are gone: a file that another message still shows (a forwarded or broadcast copy) is kept.
 */
@Singleton
class SecureFileShredder @Inject constructor(
    private val attachments: AttachmentDao,
    private val dispatchers: AetherDispatchers,
) {
    private val random = SecureRandom()

    suspend fun shred(paths: Collection<String>): Int = withContext(dispatchers.io) {
        paths.distinct().chunked(MAX_QUERY_PATHS).sumOf { some ->
            val kept = attachments.pathsInUse(some).toSet()
            some.count { path -> path !in kept && shredOne(File(path)) }
        }
    }

    private fun shredOne(file: File): Boolean {
        if (!file.isFile) return false
        runCatching {
            RandomAccessFile(file, "rws").use { raf ->
                val buffer = ByteArray(BUFFER)
                var remaining = raf.length()
                raf.seek(0)
                while (remaining > 0) {
                    random.nextBytes(buffer)
                    val n = minOf(remaining, BUFFER.toLong()).toInt()
                    raf.write(buffer, 0, n)
                    remaining -= n
                }
                raf.fd.sync()
            }
        }.onFailure { SafeLogger.w(TAG, it) { "overwrite failed; deleting anyway" } }
        return file.delete()
    }

    private companion object {
        const val TAG = "Shredder"
        const val BUFFER = 64 * 1024
        const val MAX_QUERY_PATHS = 400
    }
}
