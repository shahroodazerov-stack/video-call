package com.aether.core.sync.history

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ChecklistItemEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.entity.PollEntity
import com.aether.core.database.entity.PollOptionEntity
import com.aether.core.database.entity.PollVoteEntity
import com.aether.core.database.entity.ReactionEntity
import com.aether.core.database.entity.StarredMessageEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.database.relation.PollWithOptionsAndVotes
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.Serializable

/**
 * What hangs off a message. Files stay behind: the new device gets the key and fetches each one from the media store,
 * as for a received message. An upload that never finished has nothing to fetch and is left out.
 */
@Serializable
internal class HistoryContent(
    val attachments: List<HistoryAttachment> = emptyList(),
    val reactions: List<HistoryReaction> = emptyList(),
    val mentions: List<HistoryMention> = emptyList(),
    val linkPreview: HistoryLinkPreview? = null,
    val location: HistoryLocation? = null,
    val contacts: List<HistoryContact> = emptyList(),
    val poll: HistoryPoll? = null,
    val checklist: List<HistoryChecklistItem> = emptyList(),
    val star: HistoryStar? = null,
) {
    companion object {
        fun of(row: MessageWithRelations) = HistoryContent(
            attachments = row.orderedAttachments.filter { it.remoteId != null }.map(HistoryAttachment::of),
            reactions = row.reactions.map { HistoryReaction(it.reactorUserId, it.emoji, it.reactedAt.toEpochMilli(), it.hlc) },
            mentions = row.mentions.map { HistoryMention(it.userId, it.start, it.length) },
            linkPreview = row.linkPreview?.let(HistoryLinkPreview::of),
            location = row.location?.let(HistoryLocation::of),
            contacts = row.contactCards.map { HistoryContact(it.position, it.displayName, it.vcard, it.aetherUserId) },
            poll = row.poll?.let(HistoryPoll::of),
            checklist = row.checklistItems.map(HistoryChecklistItem::of),
            star = row.star?.let { HistoryStar(it.starredAt.toEpochMilli(), it.hlc) },
        )
    }
}

private fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

private fun String.bytes() = Base64.getDecoder().decode(this).toImmutableBytes()

private fun instant(millis: Long) = Instant.ofEpochMilli(millis)

@Serializable
internal class HistoryAttachment(
    val id: String,
    val position: Int,
    val kind: String,
    val mimeType: String,
    val fileName: String? = null,
    val sizeBytes: Long,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val pageCount: Int? = null,
    val thumbHash: String? = null,
    val waveform: String? = null,
    val remoteId: String? = null,
    val mediaKey: String? = null,
    val sha256: String? = null,
    val chunkSize: Int,
    val totalChunks: Int,
    val isHd: Boolean = false,
    val transcription: String? = null,
    val expired: Boolean = false,
    val createdAt: Long,
) {
    fun toEntity(message: Ulid) = AttachmentEntity(
        id = Ulid.parse(id),
        messageId = message,
        position = position,
        kind = AttachmentKind.valueOf(kind),
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        durationMs = durationMs,
        pageCount = pageCount,
        thumbHash = thumbHash?.bytes(),
        waveform = waveform?.bytes(),
        remoteId = remoteId,
        mediaKey = mediaKey?.bytes(),
        sha256 = sha256?.bytes(),
        transferState = if (expired) TransferState.EXPIRED else TransferState.REMOTE,
        chunkSize = chunkSize,
        totalChunks = totalChunks,
        isHd = isHd,
        transcription = transcription,
        createdAt = instant(createdAt),
        updatedAt = instant(createdAt),
    )

    companion object {
        fun of(a: AttachmentEntity) = HistoryAttachment(
            a.id.toString(),
            a.position,
            a.kind.name,
            a.mimeType,
            a.fileName,
            a.sizeBytes,
            a.width,
            a.height,
            a.durationMs,
            a.pageCount,
            a.thumbHash?.toByteArray()?.base64(),
            a.waveform?.toByteArray()?.base64(),
            a.remoteId,
            a.mediaKey?.toByteArray()?.base64(),
            a.sha256?.toByteArray()?.base64(),
            a.chunkSize,
            a.totalChunks,
            a.isHd,
            a.transcription,
            a.transferState == TransferState.EXPIRED,
            a.createdAt.toEpochMilli(),
        )
    }
}

@Serializable
internal class HistoryReaction(val userId: String, val emoji: String, val at: Long, val hlc: Long = 0) {
    fun toEntity(message: Ulid) = ReactionEntity(message, userId, emoji, instant(at), hlc = hlc)
}

@Serializable
internal class HistoryMention(val userId: String, val start: Int, val length: Int) {
    fun toEntity(message: Ulid) = MentionEntity(message, userId, start, length)
}

@Serializable
internal class HistoryLinkPreview(
    val url: String,
    val title: String? = null,
    val description: String? = null,
    val siteName: String? = null,
    val thumbHash: String? = null,
    val imageRemoteId: String? = null,
    val fetchedAt: Long,
) {
    fun toEntity(message: Ulid) =
        LinkPreviewEntity(message, url, title, description, siteName, thumbHash?.bytes(), imageRemoteId, instant(fetchedAt))

    companion object {
        fun of(p: LinkPreviewEntity) = HistoryLinkPreview(
            p.url,
            p.title,
            p.description,
            p.siteName,
            p.thumbHash?.toByteArray()?.base64(),
            p.imageRemoteId,
            p.fetchedAt.toEpochMilli(),
        )
    }
}

/** A live share arrives as its last position: only the device that started it can keep it moving. */
@Serializable
internal class HistoryLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float? = null,
    val label: String? = null,
    val address: String? = null,
    val liveUntil: Long? = null,
    val updatedAt: Long,
) {
    fun toEntity(message: Ulid) = MessageLocationEntity(
        messageId = message,
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracyMeters,
        label = label,
        address = address,
        isLive = liveUntil != null,
        liveUntil = liveUntil?.let(::instant),
        updatedAt = instant(updatedAt),
    )

    companion object {
        fun of(l: MessageLocationEntity) = HistoryLocation(
            l.latitude,
            l.longitude,
            l.accuracyMeters,
            l.label,
            l.address,
            l.liveUntil?.takeIf { l.isLive }?.toEpochMilli(),
            l.updatedAt.toEpochMilli(),
        )
    }
}

@Serializable
internal class HistoryContact(val position: Int, val name: String, val vcard: String, val userId: String? = null) {
    fun toEntity(message: Ulid) = ContactCardEntity(message, position, name, vcard, userId)
}

@Serializable
internal class HistoryPoll(
    val id: String,
    val question: String,
    val multiple: Boolean = false,
    val anonymous: Boolean = false,
    val quiz: Boolean = false,
    val correctOption: Int? = null,
    val explanation: String? = null,
    val closesAt: Long? = null,
    val closedAt: Long? = null,
    val createdAt: Long,
    val options: List<String>,
    val votes: List<HistoryVote> = emptyList(),
) {
    fun toEntity(message: Ulid) = PollEntity(
        Ulid.parse(id),
        message,
        question,
        multiple,
        anonymous,
        quiz,
        correctOption,
        explanation,
        closesAt?.let(::instant),
        closedAt?.let(::instant),
        instant(createdAt),
    )

    fun optionEntities() = options.mapIndexed { i, text -> PollOptionEntity(Ulid.parse(id), i, text) }

    fun voteEntities() = votes.map { PollVoteEntity(Ulid.parse(id), it.option, it.userId, instant(it.at), hlc = it.hlc) }

    companion object {
        fun of(p: PollWithOptionsAndVotes) = HistoryPoll(
            p.poll.id.toString(),
            p.poll.question,
            p.poll.isMultipleChoice,
            p.poll.isAnonymous,
            p.poll.isQuiz,
            p.poll.correctOptionIndex,
            p.poll.explanation,
            p.poll.closesAt?.toEpochMilli(),
            p.poll.closedAt?.toEpochMilli(),
            p.poll.createdAt.toEpochMilli(),
            p.orderedOptions.map { it.text },
            p.votes.map { HistoryVote(it.optionIndex, it.voterUserId, it.votedAt.toEpochMilli(), it.hlc) },
        )
    }
}

@Serializable
internal class HistoryVote(val option: Int, val userId: String, val at: Long, val hlc: Long = 0)

@Serializable
internal class HistoryChecklistItem(
    val id: String,
    val text: String,
    val textHlc: Long,
    val checked: Boolean = false,
    val checkedBy: String? = null,
    val checkedHlc: Long = 0,
    val position: String,
    val positionHlc: Long = 0,
    val deleted: Boolean = false,
    val deletedHlc: Long = 0,
    val createdBy: String,
    val createdAt: Long,
) {
    fun toEntity(message: Ulid) = ChecklistItemEntity(
        Ulid.parse(id),
        message,
        text,
        textHlc,
        checked,
        checkedBy,
        checkedHlc,
        position,
        positionHlc,
        deleted,
        deletedHlc,
        createdBy,
        instant(createdAt),
    )

    companion object {
        fun of(c: ChecklistItemEntity) = HistoryChecklistItem(
            c.id.toString(),
            c.text,
            c.textHlc,
            c.isChecked,
            c.checkedBy,
            c.checkedHlc,
            c.position,
            c.positionHlc,
            c.isDeleted,
            c.deletedHlc,
            c.createdBy,
            c.createdAt.toEpochMilli(),
        )
    }
}

@Serializable
internal class HistoryStar(val at: Long, val hlc: Long = 0) {
    fun toEntity(message: Ulid) = StarredMessageEntity(message, instant(at), hlc)
}
