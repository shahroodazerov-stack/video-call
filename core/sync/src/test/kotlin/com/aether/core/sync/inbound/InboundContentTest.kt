package com.aether.core.sync.inbound

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.TransferState
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.proto.wire.calendarInvite
import com.aether.core.proto.wire.contactCard
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.linkPreview
import com.aether.core.proto.wire.mediaAttachment
import com.google.protobuf.ByteString
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InboundContentTest {
    private val at = Instant.ofEpochMilli(1_700_000_000_000L)
    private val messageId = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZC")
    private val mediaId = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZE")
    private val peer = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZB")

    private fun message(body: String? = null) = MessageEntity(
        id = messageId,
        chatId = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZD"),
        senderUserId = peer.toString(),
        isOutgoing = false,
        type = MessageType.TEXT,
        body = body,
        status = MessageStatus.RECEIVED,
        timestamp = at,
    )

    @Test
    fun `a link card is kept only for a web link in the text`() {
        fun card(link: String) = content {
            linkPreview = linkPreview {
                url = link
                title = "Title"
            }
        }
        val kept = InboundContent.bundle(message("see https://example.com"), card("https://example.com"), at)
        assertEquals("Title", kept.linkPreview?.title)
        assertNull(InboundContent.bundle(message("see https://example.com"), card("https://evil.example"), at).linkPreview)
        assertNull(InboundContent.bundle(message("javascript:alert(1)"), card("javascript:alert(1)"), at).linkPreview)
    }

    @Test
    fun `attachments keep their wire metadata and get stable derived ids`() {
        val wire = content {
            attachments += mediaAttachment {
                this.mediaId = this@InboundContentTest.mediaId.toByteString()
                kind = MediaAttachment.Kind.VIDEO
                mime = "video/mp4"
                size = 4096
                width = 1280
                height = 720
                durationMs = 3_500
                thumbHash = ByteString.copyFrom(byteArrayOf(1, 2))
                waveform = ByteString.copyFrom(byteArrayOf(3))
                mediaKey = ByteString.copyFrom(ByteArray(32) { 7 })
                sha256 = ByteString.copyFrom(ByteArray(32) { 8 })
                chunkCount = 3
                chunkSize = 2048
                fileName = "clip.mp4"
            }
            attachments += mediaAttachment {
                kind = MediaAttachment.Kind.FILE
                mime = "application/pdf"
                size = 10
                mediaId = ByteString.copyFrom(byteArrayOf(1, 2, 3))
            }
        }
        val bundle = InboundContent.bundle(message("caption"), wire, at)
        val (video, doc) = bundle.attachments
        assertEquals(AttachmentKind.VIDEO, video.kind)
        assertEquals("video/mp4", video.mimeType)
        assertEquals(1280, video.width)
        assertEquals(720, video.height)
        assertEquals(3_500L, video.durationMs)
        assertEquals("clip.mp4", video.fileName)
        assertEquals(mediaId.toString(), video.remoteId)
        assertArrayEquals(byteArrayOf(1, 2), video.thumbHash!!.toByteArray())
        assertArrayEquals(byteArrayOf(3), video.waveform!!.toByteArray())
        assertEquals(3, video.totalChunks)
        assertEquals(2048, video.chunkSize)
        assertEquals(TransferState.REMOTE, video.transferState)
        assertEquals(0, video.position)

        assertEquals(AttachmentKind.DOCUMENT, doc.kind)
        assertNull(doc.remoteId, "a malformed media id is dropped")
        assertNull(doc.width)
        assertNull(doc.durationMs)
        assertNull(doc.thumbHash)
        assertNull(doc.fileName)
        assertEquals(AttachmentEntity.DEFAULT_CHUNK_SIZE, doc.chunkSize)
        assertEquals(1, doc.position)

        assertNotEquals(video.id, doc.id)
        assertEquals(video.id, InboundContent.bundle(message("caption"), wire, at).attachments[0].id)
        assertEquals("caption", bundle.message.body)
    }

    @Test
    fun `every wire kind maps to an attachment kind`() {
        val kinds = mapOf(
            MediaAttachment.Kind.IMAGE to AttachmentKind.IMAGE,
            MediaAttachment.Kind.VIDEO to AttachmentKind.VIDEO,
            MediaAttachment.Kind.VOICE_NOTE to AttachmentKind.VOICE_NOTE,
            MediaAttachment.Kind.AUDIO to AttachmentKind.AUDIO,
            MediaAttachment.Kind.FILE to AttachmentKind.DOCUMENT,
            MediaAttachment.Kind.STICKER to AttachmentKind.STICKER,
            MediaAttachment.Kind.VIDEO_CIRCLE to AttachmentKind.VIDEO_CIRCLE,
            MediaAttachment.Kind.GIF to AttachmentKind.GIF,
        )
        val wire = content { kinds.keys.forEach { k -> attachments += mediaAttachment { kind = k } } }
        val mapped = InboundContent.bundle(message(), wire, at).attachments.map { it.kind }
        assertEquals(kinds.values.toList(), mapped)
        val unknown = content { attachments += mediaAttachment { kindValue = 999 } }
        assertEquals(AttachmentKind.UNKNOWN, InboundContent.bundle(message(), unknown, at).attachments.single().kind)
    }

    @Test
    fun `a calendar invite becomes the body and a malformed card is rebuilt`() {
        val ics = "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n"
        val invite = InboundContent.bundle(message("fallback"), content { calendar = calendarInvite { this.ics = ics } }, at)
        assertEquals(ics, invite.message.body)
        val emptyInvite = InboundContent.bundle(message("fallback"), content { calendar = calendarInvite { } }, at)
        assertEquals("fallback", emptyInvite.message.body)

        val card = InboundContent.bundle(
            message(),
            content {
                contact = contactCard {
                    displayName = "Ada"
                    phoneNumbers += "+15550001"
                    vcard = "not a vcard"
                    userId = peer.toByteString()
                }
            },
            at,
        ).contactCards.single()
        assertEquals("Ada", card.displayName)
        assertTrue(card.vcard.startsWith("BEGIN:VCARD"))
        assertTrue(card.vcard.contains("TEL;TYPE=CELL:+15550001"))
        assertEquals(peer.toString(), card.aetherUserId)
    }
}
