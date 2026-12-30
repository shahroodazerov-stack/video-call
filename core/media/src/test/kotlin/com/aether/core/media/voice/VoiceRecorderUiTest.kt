package com.aether.core.media.voice

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.time.FakeClock
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.network.MediaNetworkProfile
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.network.MediaNetworkState
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.TestDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceRecorderUiTest {

    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = FakeClock()
    private val network = object : MediaNetworkProfileSource {
        override val state: StateFlow<MediaNetworkState> = MutableStateFlow(MediaNetworkState(MediaNetworkProfile.STANDARD_4G))
    }
    private lateinit var recorder: VoiceNoteRecorder
    private lateinit var controller: VoiceNoteRecorderController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val sent = mutableListOf<RecordedVoiceNote>()

    @Before
    fun setUp() {
        ShadowMediaPlayer.setMediaInfoProvider { _: DataSource -> ShadowMediaPlayer.MediaInfo(2_000, 0) }
        recorder = VoiceNoteRecorder(
            ApplicationProvider.getApplicationContext(),
            MediaWorkspace(tmp.newFolder("files"), tmp.newFolder("cache")),
            network,
            clock,
            TestDispatchers(),
        )
        controller = VoiceNoteRecorderController(recorder, TestDispatchers())
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun attach() = controller.attach(scope, lockDistancePx = 100f, cancelDistancePx = 100f, rtl = false) { sent += it }

    @Test
    fun recorderMeasuresElapsedTimeExcludingPauses() {
        recorder.start(scope)
        assertTrue(recorder.isRecording)
        clock.advanceBy(1_000)
        recorder.pause()
        recorder.pause()
        clock.advanceBy(5_000)
        recorder.resume()
        recorder.resume()
        clock.advanceBy(500)
        val note = checkNotNull(recorder.stop())
        assertEquals(1_500L, note.durationMs)
        assertEquals(1_500L, recorder.elapsedMs.value)
        assertFalse(recorder.isRecording)
        assertNull(recorder.stop())
        recorder.pause()
        recorder.resume()
    }

    @Test
    fun recorderCancelDeletesTheFile() {
        recorder.start(scope)
        clock.advanceBy(300)
        recorder.cancel()
        assertFalse(recorder.isRecording)
        assertEquals(0L, recorder.elapsedMs.value)
    }

    @Test
    fun releasingMidRecordingLeavesTheNextComposerUsable() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(0f, -150f))
        controller.release()
        assertEquals(VoiceRecordingPhase.Idle, controller.state.value.phase)
        assertFalse(recorder.isRecording)
    }

    @Test
    fun holdThenReleaseSendsLongNotesAndDiscardsShortOnes() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        assertTrue(controller.state.value.phase is VoiceRecordingPhase.Holding)
        controller.dispatch(VoiceRecordingEvent.Release)
        assertEquals(VoiceRecordingPhase.Idle, controller.state.value.phase)
        assertTrue(sent.isEmpty())

        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(-10f, -20f))
        clock.advanceBy(2_000)
        awaitElapsed(2_000)
        controller.dispatch(VoiceRecordingEvent.Release)
        assertEquals(1, sent.size)
        assertEquals("audio/ogg", sent.single().mimeType)
    }

    @Test
    fun lockedRecordingPausesResumesReviewsAndSends() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(0f, -150f))
        assertEquals(VoiceRecordingPhase.Locked, controller.state.value.phase)
        controller.dispatch(VoiceRecordingEvent.Pause)
        assertEquals(VoiceRecordingPhase.Paused, controller.state.value.phase)
        controller.dispatch(VoiceRecordingEvent.Resume)
        clock.advanceBy(3_000)
        controller.dispatch(VoiceRecordingEvent.Stop)
        val review = controller.state.value
        assertEquals(VoiceRecordingPhase.Review, review.phase)
        assertEquals(3_000L, review.reviewDurationMs)
        assertTrue(review.bitrate > 0)

        controller.togglePreview()
        assertTrue(controller.state.value.isPreviewPlaying)
        controller.seekPreview(0.5f)
        assertEquals(0.5f, controller.state.value.previewProgress)
        controller.togglePreview()
        assertFalse(controller.state.value.isPreviewPlaying)

        controller.dispatch(VoiceRecordingEvent.Send)
        assertEquals(VoiceRecordingPhase.Idle, controller.state.value.phase)
        assertEquals(3_000L, sent.single().durationMs)
    }

    @Test
    fun discardingAReviewResetsState() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(0f, -150f))
        clock.advanceBy(1_000)
        controller.dispatch(VoiceRecordingEvent.Stop)
        controller.dispatch(VoiceRecordingEvent.Cancel)
        assertEquals(VoiceRecorderUiState(), controller.state.value)
        controller.togglePreview()
        controller.seekPreview(0.2f)
        controller.release()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun slidingTowardStartCancels() {
        attach()
        controller.dispatch(VoiceRecordingEvent.Press)
        controller.dispatch(VoiceRecordingEvent.Drag(-150f, 0f))
        assertEquals(VoiceRecordingPhase.Idle, controller.state.value.phase)
        assertFalse(recorder.isRecording)
        controller.release()
    }

    @Test
    fun barWalksThroughLockPauseReviewAndSend() {
        // At the bottom of the screen, as in a chat: the lock rises above the bar.
        rule.setContent {
            AetherTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceRecorderBar(controller, onSend = { sent += it })
                }
            }
        }
        rule.onNodeWithText("برای ضبط پیام صوتی نگه دارید").assertIsDisplayed()
        rule.onNodeWithContentDescription("برای ضبط پیام صوتی نگه دارید").performTouchInput {
            down(center)
            moveBy(Offset(0f, -20f))
        }
        rule.onNodeWithText("برای لغو بکشید").assertIsDisplayed()
        rule.onNodeWithContentDescription("برای قفل کردن به بالا بکشید").assertIsDisplayed()
        rule.onNodeWithContentDescription("برای ضبط پیام صوتی نگه دارید").performTouchInput {
            moveBy(Offset(0f, -2_000f))
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("توقف موقت ضبط").performClick()
        rule.onNodeWithContentDescription("ادامه ضبط").performClick()
        clock.advanceBy(4_000)
        rule.onNodeWithContentDescription("توقف و بازبینی").performClick()
        rule.onNodeWithText("0:04 · ", substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("ارسال پیام صوتی").performClick()
        rule.waitForIdle()
        assertEquals(4_000L, sent.single().durationMs)
        rule.onNodeWithText("برای ضبط پیام صوتی نگه دارید").assertIsDisplayed()
    }

    @Test
    fun barDiscardsALockedRecording() {
        rule.setContent { AetherTheme { VoiceRecorderBar(controller, onSend = { sent += it }) } }
        rule.onNodeWithContentDescription("برای ضبط پیام صوتی نگه دارید").performTouchInput {
            down(center)
            moveBy(Offset(0f, -2_000f))
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("دور انداختن پیام صوتی").performClick()
        rule.onNodeWithText("برای ضبط پیام صوتی نگه دارید").assertIsDisplayed()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun activatingWithAScreenReaderStartsALockedRecording() {
        rule.setContent { AetherTheme { VoiceRecorderBar(controller, onSend = { sent += it }) } }
        rule.onNodeWithContentDescription("برای ضبط پیام صوتی نگه دارید").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(VoiceRecordingPhase.Locked, controller.state.value.phase)
        rule.onNodeWithContentDescription("توقف موقت ضبط").assertIsDisplayed()
        rule.onNodeWithContentDescription("دور انداختن پیام صوتی").performClick()
    }

    /** The recorder publishes elapsed time from its 50 ms sampling loop, which runs on a real-time delay. */
    private fun awaitElapsed(ms: Long) {
        val deadline = System.currentTimeMillis() + 5_000
        while (recorder.elapsedMs.value < ms && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }

    @Test
    fun formatsDurations() {
        assertEquals("0:00", formatVoiceDuration(-5))
        assertEquals("1:05", formatVoiceDuration(65_400))
    }
}
