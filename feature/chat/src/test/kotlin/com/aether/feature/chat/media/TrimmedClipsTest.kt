package com.aether.feature.chat.media

import com.aether.core.database.model.AttachmentKind
import com.aether.core.media.trim.TrimResult
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class TrimmedClipsTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a looping export goes out as a GIF with its geometry`() {
        val file = File(dir, "loop.webp").apply { writeBytes(ByteArray(64)) }
        val attachment = TrimmedClips.attachmentOf(TrimResult.Animation(file, "image/webp", 320, 180, frameCount = 24))
        assertEquals(AttachmentKind.GIF, attachment.kind)
        assertEquals("image/webp", attachment.mimeType)
        assertEquals(64L, attachment.sizeBytes)
        assertEquals(320, attachment.width)
        assertEquals(180, attachment.height)
    }
}
