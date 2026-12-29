package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.common.media.InlineNote
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.ContactCardEntity
import com.aether.core.database.entity.LinkPreviewEntity
import com.aether.core.database.entity.MentionEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageLocationEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageType
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.ChecklistOp
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.proto.wire.calendarInvite
import com.aether.core.proto.wire.checklistOp
import com.aether.core.proto.wire.contactCard
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.linkPreview as wireLinkPreview
import com.aether.core.proto.wire.location
import com.aether.core.proto.wire.mediaAttachment
import com.aether.core.proto.wire.mention
import com.aether.core.proto.wire.poll
import com.aether.core.proto.wire.pollVote
import com.aether.core.proto.wire.reply
import com.aether.core.sync.share.Ics
import com.google.protobuf.ByteString
import kotlin.math.roundToInt

/**
 * Builds the end-to-end encrypted `Content` protobuf for every outgoing chat operation. Pure (no I/O) so the
 * exact wire shape is unit-tested; the outbox seals the bytes at send time.
 */
object ChatContentCodec {
    /** Reply strips carry at most this many characters of the quoted text (proto contract). */
    const val MAX_QUOTE_CHARS = 120

    /** Forward counter at which the "Forwarded many times" label applies. */
    const val FREQUENT_FORWARD_THRESHOLD = 5

    /** Content for a new message row (text, media, location, contact, poll or checklist header). */
    fun message(
        message: MessageEntity,
        replyTo: MessageEntity? = null,
        attachments: List<AttachmentEntity> = emptyList(),
        location: MessageLocationEntity? = null,
        contactCards: List<ContactCardEntity> = emptyList(),
        poll: OutgoingPoll? = null,
        mentions: List<MentionEntity> = emptyList(),
        linkPreview: LinkPreviewEntity? = null,
    ): ByteArray = content {
        val body = message.body
        if (message.type == MessageType.CALENDAR_EVENT && body != null) calendar = invite(body) else body?.let { text = it }
        mentions.sortedBy { it.start }.forEach { m ->
            val user = if (m.userId == Mentions.EVERYONE) null else Ulid.parseOrNull(m.userId) ?: return@forEach
            this.mentions += mention {
                start = m.start
                length = m.length
                user?.let { userId = it.toByteString() }
            }
        }
        if (replyTo != null) {
            reply = reply {
                messageId = replyTo.id.toByteString()
                replyTo.senderUserId?.let { sender -> Ulid.parseOrNull(sender)?.let { author = it.toByteString() } }
                quote = MessageText.of(replyTo.type, replyTo.body).orEmpty().take(MAX_QUOTE_CHARS)
            }
        }
        attachments.sortedBy { it.position }.forEach {
            val single = attachments.size == 1
            this.attachments += it.toWire(if (single) message.body else null, single && !message.isViewOnce)
        }
        previewFor(linkPreview, body)?.let { this.linkPreview = it }
        location?.let { this.location = it.toWire() }
        contactCards.firstOrNull()?.let { card ->
            contact = contactCard {
                displayName = card.displayName
                phoneNumbers += VCard.phoneNumbers(card.vcard)
                emails += VCard.emails(card.vcard)
                VCard.organization(card.vcard)?.let { organization = it }
                vcard = card.vcard
                card.aetherUserId?.let { id -> Ulid.parseOrNull(id)?.let { userId = it.toByteString() } }
            }
        }
        poll?.let { p ->
            this.poll = poll {
                pollId = p.pollId.toByteString()
                question = p.question
                options += p.options
                multipleChoice = p.multipleChoice
                anonymous = p.anonymous
                p.closesAtMillis?.let { closesAt = it }
                p.correctOptionIndex?.let { quizAnswer = it + 1 }
                p.explanation?.let { explanation = it }
            }
        }
        if (message.type == MessageType.CHECKLIST) {
            checklist = checklistOp {
                checklistId = message.id.toByteString()
                op = ChecklistOp.Op.CREATE
                title = message.body.orEmpty()
            }
        }
        message.expireTimerSeconds?.let { expireTimerS = it.toInt() }
        flags = flagsOf(message)
        message.threadRootId?.let { threadRoot = it.toByteString() }
        sentAt = message.timestamp.toEpochMilli()
        message.scheduledAt?.let { scheduledFor = it.toEpochMilli() }
    }.toByteArray()

    /** An edit may have removed the link; then the card does not travel any more. */
    private fun previewFor(preview: LinkPreviewEntity?, body: String?) = preview?.takeIf { body != null && it.url in body }?.let { p ->
        wireLinkPreview {
            url = p.url
            p.title?.let { title = it }
            p.description?.let { description = it }
            p.thumbHash?.let { thumbHash = ByteString.copyFrom(it.toByteArray()) }
        }
    }

    /** Content-level flag bits (`Content.Flag`). */
    fun flagsOf(message: MessageEntity): Int {
        var flags = 0
        if (message.isViewOnce) flags = flags or Content.Flag.VIEW_ONCE_VALUE
        if (message.forwardCount > 0) flags = flags or Content.Flag.FORWARDED_VALUE
        if (message.forwardCount >= FREQUENT_FORWARD_THRESHOLD) flags = flags or Content.Flag.FREQUENTLY_FORWARDED_VALUE
        if (message.isSilent) flags = flags or Content.Flag.SILENT_CONTENT_VALUE
        return flags
    }

    /** A whole-ballot poll vote (empty = retract). */
    fun vote(pollId: Ulid, options: Set<Int>): ByteArray = content {
        pollVote = pollVote {
            this.pollId = pollId.toByteString()
            optionIndexes += options.sorted()
        }
    }.toByteArray()

    /** One checklist CRDT operation; [itemId] is the 32-bit wire item id. */
    fun checklist(checklistMessageId: Ulid, op: ChecklistOp.Op, itemId: Int, text: String = "", lamport: Long = 0): ByteArray = content {
        checklist = checklistOp {
            checklistId = checklistMessageId.toByteString()
            this.op = op
            this.itemId = itemId
            this.text = text
            this.lamport = lamport
        }
    }.toByteArray()

    fun attachmentKind(kind: AttachmentKind): MediaAttachment.Kind = when (kind) {
        AttachmentKind.IMAGE -> MediaAttachment.Kind.IMAGE
        AttachmentKind.VIDEO -> MediaAttachment.Kind.VIDEO
        AttachmentKind.VOICE_NOTE -> MediaAttachment.Kind.VOICE_NOTE
        AttachmentKind.VIDEO_CIRCLE -> MediaAttachment.Kind.VIDEO_CIRCLE
        AttachmentKind.AUDIO -> MediaAttachment.Kind.AUDIO
        AttachmentKind.STICKER -> MediaAttachment.Kind.STICKER
        AttachmentKind.GIF -> MediaAttachment.Kind.GIF
        AttachmentKind.DOCUMENT, AttachmentKind.UNKNOWN -> MediaAttachment.Kind.FILE
    }

    /** Message type implied by an attachment set (albums for 2+ visual items). */
    fun messageTypeFor(attachments: List<AttachmentEntity>): MessageType {
        if (attachments.size > 1) return MessageType.ALBUM
        return when (attachments.firstOrNull()?.kind) {
            AttachmentKind.IMAGE -> MessageType.IMAGE
            AttachmentKind.VIDEO -> MessageType.VIDEO
            AttachmentKind.VOICE_NOTE, AttachmentKind.AUDIO -> MessageType.VOICE_NOTE
            AttachmentKind.VIDEO_CIRCLE -> MessageType.VIDEO_CIRCLE
            AttachmentKind.STICKER -> MessageType.STICKER
            AttachmentKind.GIF -> MessageType.GIF
            AttachmentKind.DOCUMENT, AttachmentKind.UNKNOWN -> MessageType.DOCUMENT
            null -> MessageType.TEXT
        }
    }

    private fun AttachmentEntity.toWire(captionText: String?, allowInline: Boolean): MediaAttachment {
        val source = this
        return mediaAttachment {
            source.remoteId?.let { remote -> Ulid.parseOrNull(remote)?.let { mediaId = it.toByteString() } }
            if (allowInline && source.mimeType == InlineNote.MIME && source.totalChunks == 1 && source.kind == AttachmentKind.DOCUMENT) {
                source.remoteId?.let { InlineNote.uploaded.get(source.id, it) }?.let { inlineChunkV1 = ByteString.copyFrom(it) }
            }
            kind = attachmentKind(source.kind)
            mime = source.mimeType
            size = source.sizeBytes
            source.mediaKey?.let { mediaKey = ByteString.copyFrom(it.toByteArray()) }
            source.sha256?.let { sha256 = ByteString.copyFrom(it.toByteArray()) }
            source.thumbHash?.let { thumbHash = ByteString.copyFrom(it.toByteArray()) }
            source.width?.let { width = it }
            source.height?.let { height = it }
            source.durationMs?.let { durationMs = it.toInt() }
            chunkCount = source.totalChunks
            chunkSize = source.chunkSize
            captionText?.let { caption = it }
            source.fileName?.let { fileName = it }
            source.waveform?.let { waveform = ByteString.copyFrom(it.toByteArray()) }
        }
    }
}

/** Poll definition carried by a POLL message's content. */
data class OutgoingPoll(
    val pollId: Ulid,
    val question: String,
    val options: List<String>,
    val multipleChoice: Boolean,
    val anonymous: Boolean,
    val closesAtMillis: Long? = null,
    /** Quiz mode: zero-based index of the correct option. */
    val correctOptionIndex: Int? = null,
    val explanation: String? = null,
)

/** Minimal vCard 3.0 reader/writer for shared contact cards (FN, TEL, EMAIL). */
private const val LOCATION_E7 = 10_000_000.0

private fun MessageLocationEntity.toWire() = location {
    latE7 = (latitude * LOCATION_E7).roundToInt()
    lonE7 = (longitude * LOCATION_E7).roundToInt()
    accuracyMeters?.let { accuracyM = it.roundToInt().coerceAtLeast(0) }
    label?.let { name = it }
    this@toWire.address?.let { address = it }
    live = isLive
    this@toWire.liveUntil?.let { liveUntil = it.toEpochMilli() }
}

/** A calendar invite carries the event's RFC 5545 text and its UID (for RSVPs). */
private fun invite(ics: String) = calendarInvite {
    this.ics = ics
    Ics.parse(ics)?.uid?.let { eventUid = it }
}

object VCard {
    /** Largest card accepted from the wire; anything bigger is rebuilt from the structured fields. */
    const val MAX_VCARD_CHARS = 16_384

    fun build(displayName: String, phones: List<String>, emails: List<String>, organization: String? = null): String = buildString {
        append("BEGIN:VCARD\r\nVERSION:3.0\r\n")
        append("FN:").append(escape(displayName)).append("\r\n")
        append("N:").append(escape(displayName)).append(";;;;\r\n")
        organization?.takeIf { it.isNotBlank() }?.let { append("ORG:").append(escape(it)).append("\r\n") }
        phones.forEach { append("TEL;TYPE=CELL:").append(escape(it)).append("\r\n") }
        emails.forEach { append("EMAIL:").append(escape(it)).append("\r\n") }
        append("END:VCARD\r\n")
    }

    fun organization(vcard: String): String? = values(vcard, "ORG").firstOrNull()?.split(';')?.firstOrNull()?.takeIf { it.isNotBlank() }

    /** A received vCard (3.0 or 4.0) is kept verbatim for a lossless "Save to contacts" when it is well formed. */
    fun isWellFormed(vcard: String): Boolean =
        vcard.length <= MAX_VCARD_CHARS && vcard.trimStart().startsWith("BEGIN:VCARD", ignoreCase = true) &&
            vcard.contains("END:VCARD", ignoreCase = true) && displayName(vcard) != null

    fun phoneNumbers(vcard: String): List<String> = values(vcard, "TEL")

    fun emails(vcard: String): List<String> = values(vcard, "EMAIL")

    fun displayName(vcard: String): String? = values(vcard, "FN").firstOrNull()

    private fun values(vcard: String, property: String): List<String> = unfold(vcard).asSequence()
        .filter { line ->
            val name = line.substringBefore(':').substringBefore(';')
            name.equals(property, ignoreCase = true) && line.contains(':')
        }
        .map { unescape(it.substringAfter(':').removePrefix("tel:")) }
        .filter { it.isNotBlank() }
        .toList()

    /** vCard line folding: a line starting with a space or tab continues the previous one. */
    private fun unfold(vcard: String): List<String> {
        val out = mutableListOf<StringBuilder>()
        vcard.replace("\r\n", "\n").split('\n').forEach { raw ->
            val continuation = (raw.startsWith(" ") || raw.startsWith("\t")) && out.isNotEmpty()
            if (continuation) out.last().append(raw.substring(1)) else out += StringBuilder(raw)
        }
        return out.map { it.toString() }
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\n", "\\n").replace(",", "\\,").replace(";", "\\;")

    private fun unescape(value: String): String = value.replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")
}
