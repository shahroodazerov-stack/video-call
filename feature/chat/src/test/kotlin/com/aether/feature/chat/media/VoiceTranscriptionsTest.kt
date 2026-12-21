package com.aether.feature.chat.media

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.media.transcription.ModelInstallState
import com.aether.core.media.transcription.Transcriber
import com.aether.core.media.transcription.Transcript
import com.aether.core.media.transcription.TranscriptionModel
import com.aether.core.media.transcription.TranscriptionModelManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class VoiceTranscriptionsTest {
    private val clock = FakeClock(1_780_000_000_000L)
    private val note = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val english = TranscriptionModel("vosk-en", "en", "https://models.invalid/en.zip", "00", 41_000_000)
    private var installed = false
    private val installStates = MutableStateFlow<Map<String, ModelInstallState>>(emptyMap())
    private val models = mockk<TranscriptionModelManager> {
        every { modelFor(any()) } answers { english.takeIf { firstArg<String>() == "en" } }
        every { isInstalled(english) } answers { installed }
        every { states } returns installStates
        coEvery { install(english) } answers {
            installStates.value = mapOf(english.id to ModelInstallState.Downloading(20, 40))
            installed = true
            File("model")
        }
    }
    private var spoken = "see you at nine"
    private var engine = true
    private val transcriber = mockk<Transcriber> {
        every { engineAvailable } answers { engine }
        coEvery { transcribe(any(), "en", any()) } answers { Transcript(spoken, "en", 2_000) }
    }
    private val attachments = mockk<AttachmentDao>(relaxed = true) {
        coEvery { get(note) } returns mockk<AttachmentEntity> { every { localPath } returns "/data/voice.ogg" }
    }
    private val transcriptions =
        VoiceTranscriptions(attachments, models, transcriber, clock, SingleAetherDispatchers(Dispatchers.Unconfined))

    @Test
    fun `the model download is only started once the user agreed to its size`() = runTest {
        transcriptions.transcribe(note.toString(), allowDownload = false)
        assertEquals(TranscriptionStatus.NeedsModel(41_000_000), transcriptions.states.value[note.toString()])
        coVerify(exactly = 0) { models.install(any()) }

        transcriptions.transcribe(note.toString(), allowDownload = true)
        coVerify { attachments.setTranscription(note, "see you at nine", Instant.ofEpochMilli(clock.nowMillis())) }
        assertEquals(emptyMap<String, TranscriptionStatus>(), transcriptions.states.value)
    }

    @Test
    fun `silence and failures are reported instead of storing an empty transcript`() = runTest {
        installed = true
        spoken = "   "
        transcriptions.transcribe(note.toString(), allowDownload = false)
        assertEquals(TranscriptionStatus.NoSpeech, transcriptions.states.value[note.toString()])
        coVerify(exactly = 0) { attachments.setTranscription(any(), any(), any()) }

        coEvery { transcriber.transcribe(any(), any(), any()) } throws IOException("bad audio")
        transcriptions.transcribe(note.toString(), allowDownload = false)
        assertEquals(TranscriptionStatus.Failed, transcriptions.states.value[note.toString()])
    }

    @Test
    fun `a device that cannot run the engine is never offered a model download`() = runTest {
        engine = false
        transcriptions.transcribe(note.toString(), allowDownload = true)
        assertEquals(TranscriptionStatus.Unsupported, transcriptions.states.value[note.toString()])
        coVerify(exactly = 0) { models.install(any()) }
        coVerify(exactly = 0) { transcriber.transcribe(any(), any(), any()) }
    }
}
