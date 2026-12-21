package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.relation.MessageBundle
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.outbox.OutboxProcessor
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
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
    private val outbox: OutboxProcessor,
    private val addressing: ChatAddressing,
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
        if (!message.isOutgoing || message.status != MessageStatus.QUEUED || message.scheduledAt != null) return false
        if (stored.attachments.any { it.remoteId == null }) return false
        val entry = entryFor(stored.toBundle(), stored.replyTo, stored.outgoingPoll())
        val queued = outbox.enqueue(entry)
        if (queued) SafeLogger.d(TAG) { "dispatched $messageId" }
        return queued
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
 * unlinked, so plaintext does not linger in unallocated blocks of simple flash translation layers.
 */
@Singleton
class SecureFileShredder @Inject constructor(private val dispatchers: AetherDispatchers) {
    private val random = SecureRandom()

    suspend fun shred(paths: Collection<String>): Int = withContext(dispatchers.io) {
        paths.count { path -> shredOne(File(path)) }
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
    }
}
