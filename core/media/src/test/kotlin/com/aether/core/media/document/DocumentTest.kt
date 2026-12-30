package com.aether.core.media.document

import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.media.storage.MediaWorkspace
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DocumentTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("docs").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun classifiesByMimeAndExtension() {
        assertEquals(DocumentKind.PDF, DocumentKind.classify("x.bin", "application/pdf"))
        assertEquals(DocumentKind.CODE, DocumentKind.classify("Main.kt", "application/octet-stream"))
        assertEquals(DocumentKind.TEXT, DocumentKind.classify("notes", "text/plain"))
        assertEquals(DocumentKind.AUDIO, DocumentKind.classify("song.FLAC", null))
        assertEquals(DocumentKind.ARCHIVE, DocumentKind.classify("a.tar.gz", null))
        assertEquals(DocumentKind.SPREADSHEET, DocumentKind.classify("q.xlsx", null))
        assertEquals(DocumentKind.APK, DocumentKind.classify("app.apk", null))
        assertEquals(DocumentKind.OTHER, DocumentKind.classify("blob", null))
        assertTrue(DocumentKind.PDF.hasInlinePreview && !DocumentKind.ARCHIVE.hasInlinePreview)
    }

    @Test
    fun sizesAndSubtitles() {
        assertEquals("932 بایت", formatBytes(932))
        assertEquals("48 کیلوبایت", formatBytes(48 * 1024))
        assertEquals("2.4 مگابایت", formatBytes((2.4 * 1024 * 1024).toLong()))
        assertEquals("1.20 گیگابایت", formatBytes((1.2 * 1024 * 1024 * 1024).toLong()))
        val info = DocumentInfo("a.pdf", "application/pdf", 2 * 1024 * 1024, DocumentKind.PDF, pageCount = 12)
        assertEquals("2.0 مگابایت · 12 صفحه", DocumentBubbleModel(info, DocumentTransfer.READY).subtitle { "$it صفحه" })
        assertEquals("1.0 مگابایت / 2.0 مگابایت", DocumentBubbleModel(info, DocumentTransfer.UPLOADING, 0.5f).subtitle { "$it صفحه" })
        val audio = DocumentInfo("a.mp3", "audio/mpeg", 1000, DocumentKind.AUDIO, durationMs = 3_723_000)
        assertEquals("1000 بایت · 1:02:03", DocumentBubbleModel(audio, DocumentTransfer.READY).subtitle { "" })
    }

    @Test
    fun preparesSnapshotOfLocalFile() = runTest {
        val source = File(root, "report.final.TXT").apply { writeText("hello\nworld") }
        val preparer = DocumentPreparer(
            ApplicationProvider.getApplicationContext(),
            MediaWorkspace(File(root, "files"), File(root, "cache")),
            SingleAetherDispatchers(Dispatchers.Unconfined),
        ).apply { freeSpace = { Long.MAX_VALUE / 2 } }
        var last = 0f
        val prepared = preparer.prepare(Uri.fromFile(source)) { last = it }
        assertEquals(1f, last, 0f)
        assertEquals("report.final.TXT", prepared.info.fileName)
        assertEquals(DocumentKind.TEXT, prepared.info.kind)
        assertEquals(11L, prepared.info.sizeBytes)
        assertTrue(prepared.file.name.endsWith(".txt"))
        assertEquals("hello\nworld", prepared.file.readText())
        assertEquals("bin", DocumentPreparer.safeExtension("../../etc/passwd"))
        assertEquals("bin", DocumentPreparer.safeExtension("noext"))
    }

    @Test
    fun textPreviewDetectsBinaryCharsetAndTruncation() {
        val utf8 = File(root, "u.txt").apply { writeText("\uFEFFgrüße\nzweite") }
        val p = TextPreviewLoader.load(utf8)
        assertEquals(listOf("grüße", "zweite"), p.lines)
        assertEquals("UTF-8", p.charset)
        val latin = File(root, "l.txt").apply { writeBytes(byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())) }
        assertEquals("café", TextPreviewLoader.load(latin).lines.single())
        val bin = File(root, "b.bin").apply { writeBytes(byteArrayOf(1, 2, 0, 4)) }
        assertTrue(TextPreviewLoader.load(bin).isBinary)
        val big = File(root, "big.txt").apply { writeText("é".repeat(TextPreviewLoader.MAX_BYTES)) }
        val truncated = TextPreviewLoader.load(big)
        assertTrue(truncated.truncated)
        assertEquals("UTF-8", truncated.charset)
        assertFalse(truncated.isBinary)
    }

    @Test
    fun highlighterMarksTokens() {
        val palette = CodePalette(Color.Red, Color.Green, Color.Gray, Color.Blue)
        val line = """val x = "a // b" + 42 // done"""
        val styled = CodeHighlighter.highlight(line, palette, CodeHighlighter.lineCommentsFor("Main.kt"))
        assertEquals(line, styled.text)
        val colors = styled.spanStyles.associate { line.substring(it.start, it.end) to it.item.color }
        assertEquals(Color.Red, colors["val"])
        assertEquals(Color.Green, colors["\"a // b\""])
        assertEquals(Color.Blue, colors["42"])
        assertEquals(Color.Gray, colors["// done"])
        assertEquals(listOf("#"), CodeHighlighter.lineCommentsFor("x.py"))
        val c = CodeHighlighter.highlight("i--;", palette, CodeHighlighter.lineCommentsFor("a.c"))
        assertTrue(c.spanStyles.none { it.item.color == Color.Gray })
    }
}
