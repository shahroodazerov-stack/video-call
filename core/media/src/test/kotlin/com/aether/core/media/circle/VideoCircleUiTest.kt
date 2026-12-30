package com.aether.core.media.circle

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.media3.datasource.FileDataSource
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.pipeline.OutgoingMediaPipeline
import com.aether.core.media.pipeline.PreparedVideo
import com.aether.core.media.playback.AetherMediaDataSource
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.TestDispatchers
import com.aether.core.media.voice.VoiceRecordingEvent
import com.aether.core.media.voice.VoiceRecordingPhase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoCircleUiTest {

    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val capture = MutableStateFlow(VideoCircleCaptureState(canFlip = true))
    private val prepared = mockk<PreparedVideo>()
    private val pipeline = mockk<OutgoingMediaPipeline>()
    private lateinit var controller: VideoCircleController
    private val sent = mutableListOf<PreparedVideo>()

    @Before
    fun setUp() {
        // The CameraX recorder needs a real camera; its state and commands are faked so the controller logic runs.
        mockkConstructor(VideoCircleRecorder::class)
        every { anyConstructed<VideoCircleRecorder>().state } returns capture
        every { anyConstructed<VideoCircleRecorder>().start() } just runs
        every { anyConstructed<VideoCircleRecorder>().pause() } just runs
        every { anyConstructed<VideoCircleRecorder>().resume() } just runs
        every { anyConstructed<VideoCircleRecorder>().cancel() } just runs
        every { anyConstructed<VideoCircleRecorder>().flip() } just runs
        every { anyConstructed<VideoCircleRecorder>().unbind() } just runs
        coEvery { anyConstructed<VideoCircleRecorder>().bind(any(), any()) } just runs
        coEvery { anyConstructed<VideoCircleRecorder>().stop() } answers { tmp.newFile() }
        coEvery { pipeline.prepareVideo(any()) } returns prepared
        controller = VideoCircleController(
            ApplicationProvider.getApplicationContext(),
            MediaWorkspace(tmp.newFolder("f"), tmp.newFolder("c")),
            pipeline,
            TestDispatchers(),
        )
    }

    @After
    fun tearDown() = unmockkAll()

    private fun attach() =
        controller.attach(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), 100f, 100f, rtl = false) { sent += it }

    @Test
    fun releaseAfterHoldingLongEnoughEncodesAndSends() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        assertTrue(controller.state.value.phase is VoiceRecordingPhase.Holding)
        capture.value = capture.value.copy(elapsedMs = 5_000)
        assertEquals(5_000L / VideoCircleSpec.MAX_DURATION_MS.toFloat(), controller.state.value.recordProgress, 1e-4f)
        controller.dispatch(VoiceRecordingEvent.Release)
        assertEquals(listOf(prepared), sent)
        assertFalse(controller.state.value.isEncoding)
        coVerify { pipeline.prepareVideo(match { it.squareEdge == VideoCircleSpec.EDGE }) }
    }

    @Test
    fun lockedCirclePausesResumesAndDiscards() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(0f, -200f))
        assertEquals(VoiceRecordingPhase.Locked, controller.state.value.phase)
        controller.dispatch(VoiceRecordingEvent.Pause)
        controller.dispatch(VoiceRecordingEvent.Resume)
        controller.dispatch(VoiceRecordingEvent.Cancel)
        controller.flip()
        controller.release()
        verify { anyConstructed<VideoCircleRecorder>().pause() }
        verify { anyConstructed<VideoCircleRecorder>().resume() }
        verify { anyConstructed<VideoCircleRecorder>().cancel() }
        verify { anyConstructed<VideoCircleRecorder>().unbind() }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun startFailureAndEncodeFailureSurfaceErrors() {
        every { anyConstructed<VideoCircleRecorder>().start() } throws IllegalStateException("busy")
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        assertTrue(controller.state.value.error)
        assertEquals(VoiceRecordingPhase.Idle, controller.state.value.phase)

        every { anyConstructed<VideoCircleRecorder>().start() } just runs
        coEvery { pipeline.prepareVideo(any()) } throws IOException("encoder")
        capture.value = capture.value.copy(elapsedMs = 5_000)
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(0f, -200f))
        controller.dispatch(VoiceRecordingEvent.Stop)
        assertTrue(controller.state.value.error)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun overlayShowsFlipAndHandsFreeControls() {
        rule.setContent { AetherTheme { VideoCircleRecorderOverlay(controller, onSend = { sent += it }) } }
        rule.waitForIdle()
        rule.onNodeWithText("0:00").assertIsDisplayed()
        rule.onNodeWithContentDescription("تغییر دوربین").performClick()
        verify { anyConstructed<VideoCircleRecorder>().flip() }

        rule.onNodeWithContentDescription("برای ضبط پیام تصویری نگه دارید").performTouchInput {
            down(center)
            moveBy(Offset(0f, -2_000f))
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("دور انداختن پیام تصویری").assertIsDisplayed()
        capture.value = capture.value.copy(elapsedMs = 3_000)
        rule.onNodeWithContentDescription("ارسال پیام تصویری").performClick()
        rule.waitForIdle()
        assertEquals(listOf(prepared), sent)
    }

    @Test
    fun overlayReportsMissingCamera() {
        coEvery { anyConstructed<VideoCircleRecorder>().bind(any(), any()) } throws VideoCircleRecorder.NoCameraException()
        rule.setContent { AetherTheme { VideoCircleRecorderOverlay(controller, onSend = {}) } }
        rule.waitForIdle()
        rule.onNodeWithText("دوربین در دسترس نیست").assertIsDisplayed()
    }

    @Test
    fun circlePlayerTapsCycleSoundAndPause() {
        val factory = mockk<AetherMediaDataSource.Factory> { every { createDataSource() } answers { FileDataSource() } }
        rule.setContent {
            AetherTheme { VideoCirclePlayer(Uri.fromFile(File(tmp.root, "circle.mp4")), durationMs = 12_000, dataSourceFactory = factory) }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithContentDescription("پیام تصویری، 0:12")
        node.assert(SemanticsMatcher("unmute hint") { it.config[SemanticsActions.OnClick].label == "برای پخش با صدا ضربه بزنید" })
        node.performSemanticsAction(SemanticsActions.OnClick)
        node.assert(SemanticsMatcher("no hint while playing with sound") { it.config[SemanticsActions.OnClick].label == null })
        node.performTouchInput { click(center) }
        node.performTouchInput {
            down(Offset(centerX, top + 2f))
            moveTo(Offset(right - 2f, centerY))
            up()
        }
        rule.waitForIdle()
        node.assertIsDisplayed()
    }
}
