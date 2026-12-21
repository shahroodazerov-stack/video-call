package com.aether.core.media.transcription

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.media.storage.MediaWorkspace
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionTest {
    private lateinit var server: MockWebServer
    private lateinit var root: File

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        root = Files.createTempDirectory("models").toFile()
    }

    @After
    fun tearDown() {
        server.close()
        root.deleteRecursively()
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manager(model: TranscriptionModel, dispatcher: TestDispatcher) = TranscriptionModelManager(
        MediaWorkspace(File(root, "files"), File(root, "cache")),
        SingleAetherDispatchers(dispatcher),
        { OkHttpClient() },
        listOf(model),
    )

    @Test
    fun aDeviceThatCannotLoadTheSpeechEngineGetsUnavailableInsteadOfACrash() {
        assertThrows(TranscriptionUnavailableException::class.java) {
            VoskTranscriber.speechEngine { throw UnsatisfiedLinkError("dlopen failed: not 16 KB aligned") }
        }
        assertThrows(TranscriptionUnavailableException::class.java) {
            VoskTranscriber.speechEngine { throw NoClassDefFoundError("org.vosk.LibVosk") }
        }
        assertEquals(7, VoskTranscriber.speechEngine { 7 })
    }

    @Test
    fun aHostWithoutTheNativeEngineReportsItUnavailable() {
        // The unit-test JVM has no libvosk for its platform, like a device whose page size the libraries do not fit.
        val model = TranscriptionModel("vosk-en", "en", server.url("/en.zip").toString(), "00", 1)
        val transcriber = VoskTranscriber(manager(model, StandardTestDispatcher()), SingleAetherDispatchers(StandardTestDispatcher()))
        assertFalse(transcriber.engineAvailable)
        assertFalse(transcriber.engineAvailable)
    }

    @Test
    fun installsVerifiedModelAtomically() = runTest {
        val archive = zipOf("vosk-small/conf/model.conf" to "--min-active=200", "vosk-small/am/final.mdl" to "weights")
        server.enqueue(MockResponse.Builder().body(Buffer().write(archive)).build())
        val model = TranscriptionModel("m1", "en", server.url("/m1.zip").toString(), sha(archive), archive.size.toLong())
        val mgr = manager(model, StandardTestDispatcher(testScheduler))
        assertFalse(mgr.isInstalled(model))
        val dir = mgr.install(model)
        assertTrue(mgr.isInstalled(model))
        assertEquals("vosk-small", dir.name)
        assertEquals("weights", File(dir, "am/final.mdl").readText())
        assertEquals(ModelInstallState.Installed, mgr.states.value["m1"])
        assertEquals(dir, mgr.install(model))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rejectsTamperedArchive() = runTest {
        val archive = zipOf("x/a" to "a")
        server.enqueue(MockResponse.Builder().body(Buffer().write(archive)).build())
        val model = TranscriptionModel("m2", "en", server.url("/m2.zip").toString(), "00".repeat(32), archive.size.toLong())
        val mgr = manager(model, StandardTestDispatcher(testScheduler))
        val error = runCatching { mgr.install(model) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertFalse(mgr.isInstalled(model))
        assertTrue(mgr.states.value["m2"] is ModelInstallState.Failed)
    }

    @Test
    fun rejectsOversizedDownload() = runTest {
        val archive = zipOf("x/a" to "a".repeat(1000))
        server.enqueue(MockResponse.Builder().body(Buffer().write(archive)).build())
        val model = TranscriptionModel("m3", "en", server.url("/m3.zip").toString(), sha(archive), 10)
        val mgr = manager(model, StandardTestDispatcher(testScheduler))
        assertTrue(runCatching { mgr.install(model) }.exceptionOrNull() is IOException)
    }

    @Test
    fun unzipBlocksZipSlip() {
        val evil = zipOf("../escape.txt" to "pwned")
        val dest = File(root, "dest").apply { mkdirs() }
        assertThrows(IOException::class.java) { TranscriptionModelManager.unzip(ByteArrayInputStream(evil), dest) }
        assertFalse(File(root, "escape.txt").exists())
    }

    @Test
    fun catalogChecksumsAreWellFormed() {
        VoskModelCatalog.models.forEach {
            assertEquals(32, TranscriptionModelManager.hexToBytes(it.sha256Hex).size)
            assertTrue(it.url.startsWith("https://"))
        }
        assertEquals("es", VoskModelCatalog.forLanguage("es")?.language)
    }

    @Test
    fun voskJsonParsing() {
        assertEquals("hello world", VoskTranscriber.textOf("{\"text\" : \"hello world\"}", "text"))
        assertEquals("", VoskTranscriber.textOf("not json", "text"))
        assertEquals("a b", VoskTranscriber.joinPartial("a", "b"))
        assertEquals("b", VoskTranscriber.joinPartial("", "b"))
    }

    @Test
    fun resamplerDownmixesAndPreservesPitch() {
        val inRate = 48_000
        val seconds = 1
        val freq = 440.0
        val stereo = ShortArray(inRate * seconds * 2) {
            val frame = it / 2
            (sin(2 * PI * freq * frame / inRate) * 10_000).toInt().toShort()
        }
        val r = PcmResampler(inRate, 2)
        // Feed in odd-sized decoder blocks to exercise carry-over state.
        val out = mutableListOf<Short>()
        var i = 0
        while (i < stereo.size) {
            val n = minOf(1_234 * 2, stereo.size - i)
            out += r.process(stereo.copyOfRange(i, i + n)).toList()
            i += n
        }
        out += r.flush().toList()
        assertEquals(16_000.0, out.size.toDouble(), 2.0)
        val crossings = out.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
        assertEquals(440.0, crossings.toDouble(), 2.0)
    }

    @Test
    fun resamplerUpsamples() {
        val r = PcmResampler(8_000, 1)
        val out = r.process(ShortArray(8_000) { (it % 100).toShort() }) + r.flush()
        assertEquals(16_000.0, out.size.toDouble(), 2.0)
        assertEquals(0.toShort(), out[0])
        assertTrue(out[1] in 0..1)
    }
}
