package com.aether.core.sync.inbound

import com.aether.core.common.id.Ulid
import com.aether.core.common.media.InlineNote
import com.aether.core.database.dao.PollDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageBundle
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.proto.wire.Poll
import com.aether.core.sync.chat.Mentions
import com.aether.core.sync.chat.VCard
import com.google.protobuf.ByteString
import java.time.Instant

/**
 * Maps the child payloads of a received message `Content` (attachments, location, contact card, poll definition) to
 * rows, so incoming media, view-once messages, polls and quizzes render exactly like the sender's copy.
 */
internal object InboundContent {
    /** Matches `ChatContentCodec.FREQUENT_FORWARD_THRESHOLD` on the sending side. */
    const val FREQUENT_FORWARD_COUNT = 5
    private const val E7 = 10_000_000.0
    private const val ID_SUFFIX_BYTES = 4
    private const val MAX_PREVIEW_TITLE = 300
    private const val MAX_PREVIEW_DESCRIPTION = 1_000
    private const val MAX_THUMB_HASH = 64

    fun bundle(message: MessageEntity, content: Content, receivedAt: Instant): MessageBundle {
        val id = message.id
        val attachments = content.attachmentsList.mapIndexed { index, wire -> attachment(id, index, wire, receivedAt) }
        if (!message.isViewOnce && attachments.size == 1) {
            rememberNote(attachments.single(), content.getAttachments(0))
        }
        val location = if (content.hasLocation()) {
            val loc = content.location
            MessageLocationEntity(
                messageId = id,
                latitude = loc.latE7 / E7,
                longitude = loc.lonE7 / E7,
                accuracyMeters = loc.accuracyM.takeIf { it > 0 }?.toFloat(),
                label = loc.name.takeIf { it.isNotEmpty() },
                address = loc.address.takeIf { it.isNotEmpty() },
                isLive = loc.live,
                liveUntil = loc.liveUntil.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
                updatedAt = receivedAt,
            )
        } else {
            null
        }
        val cards = if (content.hasContact()) {
            val card = content.contact
            listOf(
                ContactCardEntity(
                    messageId = id,
                    position = 0,
                    displayName = card.displayName,
                    vcard = card.vcard.takeIf { it.isNotEmpty() && VCard.isWellFormed(it) }
                        ?: VCard.build(card.displayName, card.phoneNumbersList, card.emailsList, card.organization),
                    aetherUserId = card.userId.ulidOrNull()?.toString(),
                ),
            )
        } else {
            emptyList()
        }
        val body = when {
            content.hasChecklist() -> content.checklist.title.takeIf { it.isNotEmpty() } ?: message.body
            content.hasPoll() -> content.poll.question
            content.hasCalendar() -> content.calendar.ics.takeIf { it.isNotEmpty() } ?: message.body
            else -> message.body
        }
        val textLength = body?.length ?: 0
        val mentions = content.mentionsList
            .filter { it.length > 0 && it.start.toLong() + it.length <= textLength }
            .mapNotNull { m ->
                val user = if (m.userId.isEmpty) Mentions.EVERYONE else m.userId.ulidOrNull()?.toString() ?: return@mapNotNull null
                MentionEntity(id, user, m.start, m.length)
            }
            .distinctBy { it.start }
        return MessageBundle(
            message.copy(body = body),
            attachments = attachments,
            mentions = mentions,
            linkPreview = linkPreview(id, content, body, receivedAt),
            location = location,
            contactCards = cards,
        )
    }

    /** The sender's card, kept only for a web link that is really in the text, so it cannot point somewhere else. */
    private fun linkPreview(id: Ulid, content: Content, body: String?, at: Instant): LinkPreviewEntity? {
        if (!content.hasLinkPreview() || body == null) return null
        val wire = content.linkPreview
        val isWeb = wire.url.startsWith("https://", ignoreCase = true) || wire.url.startsWith("http://", ignoreCase = true)
        if (!isWeb || wire.url !in body) return null
        return LinkPreviewEntity(
            messageId = id,
            url = wire.url,
            title = wire.title.take(MAX_PREVIEW_TITLE).takeIf { it.isNotBlank() },
            description = wire.description.take(MAX_PREVIEW_DESCRIPTION).takeIf { it.isNotBlank() },
            thumbHash = wire.thumbHash.takeIf { it.size() <= MAX_THUMB_HASH }?.bytesOrNull(),
            fetchedAt = at,
        )
    }

    suspend fun createPoll(polls: PollDao, messageId: Ulid, poll: Poll, receivedAt: Instant) {
        val pollId = poll.pollId.ulidOrNull() ?: return
        if (polls.get(pollId) != null || poll.optionsCount < 2) return
        val quizIndex = (poll.quizAnswer - 1).takeIf { poll.quizAnswer > 0 && it < poll.optionsCount }
        val entity = PollEntity(
            id = pollId,
            messageId = messageId,
            question = poll.question,
            isMultipleChoice = poll.multipleChoice && quizIndex == null,
            isAnonymous = poll.anonymous,
            isQuiz = quizIndex != null,
            correctOptionIndex = quizIndex,
            explanation = poll.explanation.takeIf { it.isNotEmpty() },
            closesAt = poll.closesAt.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
            createdAt = receivedAt,
        )
        polls.create(entity, poll.optionsList)
    }

    private fun rememberNote(row: AttachmentEntity, wire: MediaAttachment) {
        val remote = row.remoteId ?: return
        if (row.kind == AttachmentKind.DOCUMENT && row.mimeType == InlineNote.MIME && row.totalChunks == 1 &&
            wire.mediaKey.size() == 32 && wire.sha256.size() == 32 && wire.inlineChunkV1.size() in 1..InlineNote.LIMIT
        ) {
            InlineNote.received.put(row.id, remote, row.sizeBytes, wire.inlineChunkV1.toByteArray())
        }
    }

    private fun attachment(messageId: Ulid, position: Int, wire: MediaAttachment, at: Instant) = AttachmentEntity(
        id = derivedId(messageId, position + 1),
        messageId = messageId,
        position = position,
        kind = kindOf(wire.kind),
        mimeType = wire.mime,
        fileName = wire.fileName.takeIf { it.isNotEmpty() },
        sizeBytes = wire.size,
        width = wire.width.takeIf { it > 0 },
        height = wire.height.takeIf { it > 0 },
        durationMs = wire.durationMs.takeIf { it > 0 }?.toLong(),
        thumbHash = wire.thumbHash.bytesOrNull(),
        waveform = wire.waveform.bytesOrNull(),
        remoteId = wire.mediaId.ulidOrNull()?.toString(),
        mediaKey = wire.mediaKey.bytesOrNull(),
        sha256 = wire.sha256.bytesOrNull(),
        transferState = TransferState.REMOTE,
        chunkSize = wire.chunkSize.takeIf { it > 0 } ?: AttachmentEntity.DEFAULT_CHUNK_SIZE,
        totalChunks = wire.chunkCount,
        createdAt = at,
        updatedAt = at,
    )

    private fun kindOf(kind: MediaAttachment.Kind): AttachmentKind = when (kind) {
        MediaAttachment.Kind.IMAGE -> AttachmentKind.IMAGE
        MediaAttachment.Kind.VIDEO -> AttachmentKind.VIDEO
        MediaAttachment.Kind.VOICE_NOTE -> AttachmentKind.VOICE_NOTE
        MediaAttachment.Kind.AUDIO -> AttachmentKind.AUDIO
        MediaAttachment.Kind.FILE -> AttachmentKind.DOCUMENT
        MediaAttachment.Kind.STICKER -> AttachmentKind.STICKER
        MediaAttachment.Kind.VIDEO_CIRCLE -> AttachmentKind.VIDEO_CIRCLE
        MediaAttachment.Kind.GIF -> AttachmentKind.GIF
        else -> AttachmentKind.UNKNOWN
    }

    /** Stable child-row id: the message id with its last four bytes replaced by [index] (unique per message). */
    private fun derivedId(messageId: Ulid, index: Int): Ulid {
        val bytes = messageId.toBytes()
        for (i in 0 until ID_SUFFIX_BYTES) {
            bytes[Ulid.BYTES - ID_SUFFIX_BYTES + i] = (index shr (Byte.SIZE_BITS * (ID_SUFFIX_BYTES - 1 - i))).toByte()
        }
        return Ulid.fromBytes(bytes)
    }

    private fun ByteString.bytesOrNull() = takeIf { !it.isEmpty }?.toByteArray()?.toImmutableBytes()

    private fun ByteString.ulidOrNull(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()
}
