package com.aether.core.webrtc.ultralow

import com.aether.core.network.stealth.CallMediaKind
import com.aether.core.network.stealth.CallMediaPacket
import com.aether.core.network.stealth.StealthCallChannel
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UltraLowCallingSuiteTest {
    @Test
    fun semanticSpeechCompressesPersianAndEnglishFor320BpsAndExtractsVisemes() {
        val persian = "سلام، حالم خوبه، الان میام"
        assertEquals(SemanticLanguage.PERSIAN, SemanticSpeechEngine.detectLanguage(persian))
        assertEquals(SemanticLanguage.ENGLISH, SemanticSpeechEngine.detectLanguage("hello all good"))

        val prosody = SpeechProsody(pitchLevel = 10, rateLevel = 9)
        val pkt = SemanticSpeechPacket(
            utteranceSeq = 12,
            language = SemanticLanguage.PERSIAN,
            text = persian,
            isFinal = true,
            isQuestion = false,
            isUrgent = true,
            prosody = prosody,
        )
        val wire = pkt.encode()
        assertTrue("320 b/s Persian semantic packet should stay compact (was ${wire.size} B)", wire.size <= 64)
        val decoded = SemanticSpeechPacket.decode(wire)
        assertEquals(pkt, decoded)

        val visemes = SemanticSpeechEngine.textToVisemes(persian, prosody)
        assertTrue(visemes.any { it.jawOpen > 0.7f }) // آ / ا
        assertTrue(visemes.any { it.mouthFunnel > 0.7f }) // و
        assertTrue(visemes.any { it.mouthSmile > 0.5f }) // ی

        val pcm = ShortArray(400) { i -> (sin(2.0 * PI * 220.0 * i / 8000.0) * 18_000.0).toInt().toShort() }
        val est = SemanticSpeechEngine.estimateProsody(pcm)
        assertTrue(est.pitchMultiplier in 0.7f..1.5f)
        assertTrue(est.rateMultiplier in 0.75f..1.5f)
    }

    @Test
    fun faceMeshCodecDeformerAndInterpolatorOperateAtUnder2Kbps() {
        val codec = FaceMeshCodec()
        val extractor = AudioAndFaceBoxMotionExtractor()
        val speech = ShortArray(200) { i -> (sin(2.0 * PI * 200.0 * i / 8000.0) * 22_000.0).toInt().toShort() }
        val frame1 = extractor.extract(100L, speech, HardwareFaceBox(0.55f, 0.48f, 0.38f, 0.42f))
        val keyWire = codec.encode(frame1, forceKeyframe = true)
        assertEquals(FaceMotionFrame.KEYFRAME_BYTES, keyWire.size)
        val dec1 = codec.decode(keyWire, 100L)
        assertEquals(frame1.jawOpen, dec1.jawOpen, 0.04f)

        // Small lip change encodes as tiny sparse delta (< 14 B -> < 1.2 kbps at 10 fps!)
        val frame2 = frame1.copy(timestampMs = 200L, jawOpen = (frame1.jawOpen + 0.25f).coerceAtMost(0.95f))
        val deltaWire = codec.encode(frame2)
        assertTrue("expected compact delta < 14 B, got ${deltaWire.size}", deltaWire.size < 14)
        val dec2 = codec.decode(deltaWire, 200L)
        assertEquals(frame2.jawOpen, dec2.jawOpen, 0.04f)

        // 60 fps interpolator + pure-Kotlin mesh deformer moves center mouth vertices while pinning outer borders.
        val interp = FaceMotionInterpolator()
        interp.pushTarget(frame2.copy(eyeBlinkLeft = 1f, eyeBlinkRight = 1f, yawDeg = 15f))
        val stepped = interp.step(16.6f)
        assertTrue(stepped.jawOpen > 0f && stepped.eyeBlinkLeft > 0f)

        val deformer = FaceMeshDeformer()
        val neutralMesh = deformer.deform(FaceMotionFrame.NEUTRAL)
        val activeMesh = deformer.deform(frame2.copy(jawOpen = 0.9f, eyeBlinkLeft = 0.9f, yawDeg = 18f))
        // Corner vertex (0,0) stays pinned at (-1, +1) -> zero black edges.
        assertEquals(-1f, activeMesh[0], 0.001f)
        assertEquals(1f, activeMesh[1], 0.001f)
        // Center face vertices deform measurably.
        val centerIdx = (deformer.vertexCount / 2) * 4
        val displacement = abs(activeMesh[centerIdx] - neutralMesh[centerIdx]) +
            abs(activeMesh[centerIdx + 1] - neutralMesh[centerIdx + 1])
        assertTrue("expected non-zero facial mesh deformation", displacement > 0.005f)
    }

    @Test
    fun portraitVaultEncryptsAtRestMatchesSha256AndWipesCleanly() {
        val dir = Files.createTempDirectory("aether-portrait-vault").toFile()
        try {
            val key = ByteArray(32) { (it * 7 + 3).toByte() }
            val vault = PortraitVault(dir, key)
            val portrait = ByteArray(1_100) { (it * 13).toByte() }

            val chunks = vault.splitForTransfer(portrait, chunkSize = 384)
            assertEquals(3, chunks.size)
            assertNull(vault.acceptChunk("bob", PortraitTransferChunk.decode(chunks[0].encode())))
            assertNull(vault.acceptChunk("bob", PortraitTransferChunk.decode(chunks[1].encode())))
            val assembled = vault.acceptChunk("bob", PortraitTransferChunk.decode(chunks[2].encode()))
            assertNotNull(assembled)
            assertArrayEquals(portrait, assembled)

            val expectedHash = PortraitVault.sha256(portrait)
            assertTrue(vault.hasMatchingPortrait("bob", expectedHash))
            assertArrayEquals(portrait, vault.load("bob"))

            // Stored ciphertext on disk must NOT equal plaintext portrait.
            val diskFile = dir.listFiles()?.first()
            assertNotNull(diskFile)
            assertFalse(diskFile?.readBytes()?.contentEquals(portrait) == true)

            vault.wipeContact("bob")
            assertNull(vault.load("bob"))
            assertFalse(vault.hasMatchingPortrait("bob", expectedHash))
            vault.wipeAll()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun surroundingsBudgetAndBitrateLadderFsmTraverse1MbpsDownTo320Bps() {
        assertEquals(96, SurroundingsRoiCodec.budgetFor(4_500L).widthPx)
        assertEquals(128, SurroundingsRoiCodec.budgetFor(10_000L).widthPx)
        assertEquals(160, SurroundingsRoiCodec.budgetFor(20_000L).widthPx)

        val roi = SurroundingsRoiCodec.buildTapToSharpenRequest(0.5f, 0.5f)
        assertTrue(roi.width in 90..115)

        val fsm = BitrateLadderFsm(initialGear = CallGear.G4_LOW_PIXEL_VIDEO, stealthMode = true, initialNowMs = 0L)
        fsm.setConstantCadenceRequested(true)

        // 1. Healthy 12 kbps stealth -> downshifts cleanly from G4 to G3 Face-Mesh after 1.5 s hold, with Constant-Cadence Cover ON
        fsm.onSample(LadderLinkSample(12_000L, rttMs = 200, nowMs = 1_000L))
        val s1 = fsm.onSample(LadderLinkSample(12_000L, rttMs = 200, nowMs = 2_600L))
        assertEquals(CallGear.G3_TALKING_HEAD_OR_ROI, s1.gear)
        assertTrue(s1.constantCadenceActive)
        assertTrue(s1.modePill.startsWith("نگاره چهره"))

        // 2. Switch to Surroundings mode
        val sSurr = fsm.setVisualMode(VisualCallMode.SURROUNDINGS_ROI)
        assertTrue(sSurr.modePill.startsWith("نمای پیرامون"))

        // 3. Drop to 1.8 kbps -> G2 Sub-2k Voice, DTX enabled, Constant-Cadence automatically paused (< 4 kbps)
        fsm.onSample(LadderLinkSample(1_800L, rttMs = 450, nowMs = 3_000L))
        val s2 = fsm.onSample(LadderLinkSample(1_800L, rttMs = 450, nowMs = 5_000L))
        assertEquals(CallGear.G2_SUB2K_VOICE, s2.gear)
        assertFalse(s2.constantCadenceActive)
        assertTrue(s2.dtxEnabled)

        // 4. Severe 320 b/s blackout -> instant shift to G1 Semantic Speech + Auto-Burst Walkie!
        val s3 = fsm.onSample(LadderLinkSample(320L, rttMs = 2_200, stallMs = 3_100L, nowMs = 5_500L))
        assertEquals(CallGear.G1_SEMANTIC_BLACKOUT, s3.gear)
        assertEquals(CallPlayoutMode.AUTO_BURST_WALKIE, s3.playoutMode)
        assertEquals("گفتار معنایی · 320 بیت بر ثانیه", s3.modePill)
    }

    @Test
    fun stealthCallSessionEndToEndDirectionalSFrameVoiceSemanticFaceMeshAndRoi() = runTest(UnconfinedTestDispatcher()) {
        val aliceToBob = MutableSharedFlow<CallMediaPacket>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val bobToAlice = MutableSharedFlow<CallMediaPacket>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        val aliceChannel = object : StealthCallChannel {
            override val incomingPackets: Flow<CallMediaPacket> = bobToAlice
            override suspend fun sendPacket(packet: CallMediaPacket): Boolean {
                aliceToBob.emit(packet)
                return true
            }
        }
        val bobChannel = object : StealthCallChannel {
            override val incomingPackets: Flow<CallMediaPacket> = aliceToBob
            override suspend fun sendPacket(packet: CallMediaPacket): Boolean {
                bobToAlice.emit(packet)
                return true
            }
        }

        val voiceBridge = object : UltraLowVoiceBridge {
            override val activeVoiceKind: CallMediaKind = CallMediaKind.VOICE_LPC10
            override fun encodeSuperframe(pcm8k: ShortArray, lowBitrate: Boolean): Pair<ByteArray, Boolean> =
                byteArrayOf(0x41, 0x01, 0x02, 0x03) to pcm8k.all { it == 0.toShort() }
            override fun decodeSuperframe(kind: CallMediaKind, payload: ByteArray): ShortArray =
                ShortArray(200) { 1234 }
        }

        val spokenByBobTts = mutableListOf<String>()
        val fakeTts = object : OfflineSpeechSynthesizer {
            override fun isLanguageSupported(language: SemanticLanguage): Boolean = true
            override fun speak(packet: SemanticSpeechPacket): Boolean {
                spokenByBobTts += packet.text
                return true
            }
            override fun stop() = Unit
            override fun close() = Unit
        }

        val bobAudioReceived = mutableListOf<Int>()
        val bobDir = Files.createTempDirectory("aether-bob-vault").toFile()
        val vaultKey = ByteArray(32) { 0x3C.toByte() }
        val bobVault = PortraitVault(bobDir, vaultKey)
        try {
            val sharedSFrameMasterKey = ByteArray(32) { (it + 11).toByte() }
            val alice = StealthCallSession(
                contactId = "bob",
                channel = aliceChannel,
                voiceBridge = voiceBridge,
                portraitVault = null,
                stealthMode = true,
            )
            val bob = StealthCallSession(
                contactId = "alice",
                channel = bobChannel,
                voiceBridge = voiceBridge,
                portraitVault = bobVault,
                tts = fakeTts,
                onRemoteAudioPcm = { pcm -> bobAudioReceived += pcm.size },
                stealthMode = true,
            )

            val alicePortrait = ByteArray(512) { 0x55.toByte() }
            val callId = alice.startOutgoing(
                scope = backgroundScope,
                sframeKey32 = sharedSFrameMasterKey,
                sealedKeyBundle = ByteArray(64) { 0xAA.toByte() },
                localPortrait = alicePortrait,
            )
            advanceUntilIdle()
            bob.acceptIncoming(backgroundScope, callId, sharedSFrameMasterKey)
            advanceUntilIdle()
            assertTrue(
                "alice not connected: alice=${alice.state.value} bob=${bob.state.value} subs=${bobToAlice.subscriptionCount.value}",
                alice.state.value.connected,
            )
            assertTrue(bob.state.value.connected)

            // 1. SFrame-encrypted Voice TX -> RX
            assertTrue(alice.sendVoicePcm(ShortArray(200) { 2000 }))
            advanceUntilIdle()
            assertEquals(listOf(200), bobAudioReceived)

            // 2. SFrame-encrypted 320 b/s Persian Semantic Speech -> Bob live captions + opt-in TTS
            bob.setSynthesizedTtsEnabled(true)
            assertTrue(alice.sendSemanticUtterance("سلام، وضعیت خوبه؟", SemanticLanguage.PERSIAN))
            advanceUntilIdle()
            assertEquals("سلام، وضعیت خوبه؟", bob.state.value.captions.last().text)
            assertEquals(listOf("سلام، وضعیت خوبه؟"), spokenByBobTts)

            // 3. Encrypted Portrait transfer + Face-Mesh motion frame + 1-tap Reality Snapshot
            assertTrue(alice.sendLocalPortraitChunks(alicePortrait))
            assertTrue(alice.sendFaceMotion(FaceMotionFrame(timestampMs = 500L, jawOpen = 0.75f, yawDeg = 12f), forceKeyframe = true))
            val snap = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
            assertTrue(alice.sendRealitySnapshot(snap))
            advanceUntilIdle()
            assertArrayEquals(alicePortrait, bob.state.value.peerPortraitBytes)
            assertEquals(0.75f, bob.state.value.latestFaceMotion.jawOpen, 0.05f)
            assertArrayEquals(snap, bob.state.value.latestRealitySnapshot)

            // 4. Bob taps to sharpen surroundings -> Alice receives 6-byte ROI request
            assertTrue(bob.requestTapToSharpen(0.6f, 0.4f))
            advanceUntilIdle()
            assertNotNull(alice.state.value.activeRoiRequest)

            alice.hangup()
            bob.hangup()
            advanceUntilIdle()
            assertFalse(alice.state.value.active)
            assertFalse(bob.state.value.active)
        } finally {
            bobDir.deleteRecursively()
        }
    }
}
