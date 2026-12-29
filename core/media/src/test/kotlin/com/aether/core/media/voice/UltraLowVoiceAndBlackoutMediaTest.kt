package com.aether.core.media.voice

import com.aether.core.media.image.DocumentScanCodec
import com.aether.core.media.image.ProgressiveImagePacket
import com.aether.core.media.image.ProgressivePhotoLayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraLowVoiceAndBlackoutMediaTest {
    private fun makeVoicedSpeech(samples: Int, freqHz: Double = 180.0): ShortArray = ShortArray(samples) { i ->
        val t = i.toDouble() / 8_000.0
        val v = 0.55 * sin(2.0 * PI * freqHz * t) + 0.25 * sin(2.0 * PI * (freqHz * 3.0) * t)
        (v * 24_000.0).toInt().toShort()
    }

    @Test
    fun lpc10VocoderEncodes1280And1600BpsAndSynthesizesStableAudio() {
        for (mode in Lpc10Vocoder.Mode.entries) {
            val enc = Lpc10Vocoder(mode)
            val dec = Lpc10Vocoder(mode)
            val pcm = makeVoicedSpeech(Lpc10Vocoder.FRAME_SAMPLES * 4)
            assertTrue(enc.isSpeechActive(pcm, 0))
            assertFalse(enc.isSpeechActive(ShortArray(Lpc10Vocoder.FRAME_SAMPLES), 0))

            var peak = 0
            for (f in 0 until 4) {
                val wire = enc.encodeFrame(pcm, f * Lpc10Vocoder.FRAME_SAMPLES)
                assertEquals(mode.bytesPerFrame, wire.size)
                val out = dec.decodeFrame(wire, 0)
                assertEquals(Lpc10Vocoder.FRAME_SAMPLES, out.size)
                out.forEach { s -> peak = maxOf(peak, abs(s.toInt())) }
            }
            assertTrue("synthesized speech energy should be audible (peak=$peak)", peak > 500)

            // Stability check on extreme/corrupt frame bytes and comfort noise.
            val extreme = dec.decodeFrame(ByteArray(mode.bytesPerFrame) { 0xFF.toByte() }, 0)
            assertEquals(Lpc10Vocoder.FRAME_SAMPLES, extreme.size)
            assertEquals(Lpc10Vocoder.FRAME_SAMPLES, dec.decodeComfortNoise().size)
            enc.reset()
            dec.reset()
        }
    }

    @Test
    fun ultraLowVoiceEngineFallsBackToLpc10AppliesDtxAndRoundTripsSuperframes() {
        val engine = UltraLowVoiceEngine(
            requestedTier = VoiceCodecTier.CODEC2_700C,
            codec2Available = { false },
        )
        assertEquals(VoiceCodecTier.LPC10_1280, engine.activeTier)

        // Pure silence -> DTX drops every frame payload (only 3-byte header!).
        val silent = ShortArray(Lpc10Vocoder.FRAME_SAMPLES * 8)
        val silentSuper = engine.encodeSuperframe(silent)
        assertTrue(silentSuper.allSilent)
        assertEquals(0, silentSuper.voicedFrames)
        assertEquals(UltraLowVoiceEngine.SUPERFRAME_HEADER_LEN, silentSuper.wireBytes.size)
        assertEquals(silent.size, engine.decodeSuperframe(silentSuper.wireBytes).size)

        // Active speech -> switches cleanly to 1,600 b/s and round-trips through post-filter.
        assertEquals(VoiceCodecTier.LPC10_1600, engine.setTier(VoiceCodecTier.CODEC2_1300))
        val speech = makeVoicedSpeech(Lpc10Vocoder.FRAME_SAMPLES * 8)
        val encoded = engine.encodeSuperframe(speech)
        assertFalse(encoded.allSilent)
        assertEquals(8, encoded.voicedFrames)
        assertEquals(3 + 8 * 5, encoded.wireBytes.size) // 43 B for 200 ms = 1,720 b/s gross!
        val decoded = engine.decodeSuperframe(encoded.wireBytes)
        assertEquals(speech.size, decoded.size)
        assertTrue(decoded.any { abs(it.toInt()) > 400 })
        engine.close()
    }

    @Test
    fun streamingWalkieNotePlaysFirstChunkImmediatelyAndHandlesOutOfOrderChunks() {
        val noteId = ByteArray(16) { 0x44.toByte() }
        val encEngine = UltraLowVoiceEngine(VoiceCodecTier.CODEC2_450, codec2Available = { false })
        val decEngine = UltraLowVoiceEngine(VoiceCodecTier.CODEC2_450, codec2Available = { false })
        val streamer = StreamingWalkieNoteEncoder(noteId, encEngine, targetChunkBytes = 90)
        val decoder = StreamingWalkieNoteDecoder(decEngine)

        val chunks = mutableListOf<WalkieNoteChunk>()
        val block = makeVoicedSpeech(Lpc10Vocoder.FRAME_SAMPLES * 8) // 200 ms speech
        repeat(8) {
            chunks += streamer.feedPcm(block)
        }
        chunks += streamer.finish()
        assertTrue("expected multiple progressive chunks, got ${chunks.size}", chunks.size >= 3)

        // Feed chunk 1 before chunk 0 -> buffered until chunk 0 arrives, then both play immediately!
        assertEquals(0, decoder.acceptChunk(WalkieNoteChunk.decode(chunks[1].encode())).size)
        val immediatePcm = decoder.acceptChunk(WalkieNoteChunk.decode(chunks[0].encode()))
        assertTrue("chunk 0 must immediately yield playable PCM", immediatePcm.size >= block.size * 2)
        assertFalse(decoder.completed)

        for (i in 2 until chunks.size) {
            decoder.acceptChunk(WalkieNoteChunk.decode(chunks[i].encode()))
        }
        assertTrue(decoder.completed)
    }

    @Test
    fun documentScan1BitCompressesTextPageUnder1200BytesAndRemovesShadows() {
        val w = 320
        val h = 420
        val luma = ByteArray(w * h)
        // Simulate uneven phone camera shadow across paper (bright left 230 -> dim right 140)
        // plus horizontal crisp dark text strokes.
        for (y in 0 until h) {
            val isTextRow = (y in 40..380) && ((y % 24) in 0..4)
            for (x in 0 until w) {
                val paperBg = (230 - (x * 90) / w).coerceIn(120, 240)
                val isInk = isTextRow && (x in 24..296) && ((x % 12) in 0..5)
                luma[y * w + x] = (if (isInk) paperBg - 95 else paperBg).coerceIn(0, 255).toByte()
            }
        }

        val scanBytes = DocumentScanCodec.encodeGrayscaleDocument(luma, w, h)
        assertTrue("1-bit document scan was ${scanBytes.size} B, expected < 1200 B", scanBytes.size < 1200)

        val decoded = DocumentScanCodec.decodeToGrayscale(scanBytes)
        assertEquals(w, decoded.width)
        assertEquals(h, decoded.height)
        // Verify dark text ink survived shadow normalization while paper margins stayed white (48 % 24 == 0, 26 % 12 == 2).
        assertEquals(0.toByte(), decoded.luma[48 * w + 26])
        assertEquals(0xFF.toByte(), decoded.luma[10 * w + 10])
        assertEquals(0xFF.toByte(), decoded.luma[10 * w + 310])

        val pkt = ProgressiveImagePacket(
            imageId = ByteArray(16) { 0x7E.toByte() },
            layer = ProgressivePhotoLayer.DOCUMENT_SCAN_1BIT,
            width = w,
            height = h,
            payload = scanBytes,
        )
        val roundTrip = ProgressiveImagePacket.decode(pkt.encode())
        assertEquals(pkt, roundTrip)
        assertArrayEquals(scanBytes, roundTrip.payload)
    }
}
