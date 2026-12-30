package com.aether.core.media.trim

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.video.VideoInfo
import com.aether.core.media.video.VideoPreset
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoTrimmerScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val source = Uri.parse("content://media/video/9")
    private val info = VideoInfo(1920, 1080, 0, 20_000, 4_000_000, hasAudio = true, mimeType = "video/avc")
    private val animation = TrimResult.Animation(File("out.gif"), "image/gif", 320, 180, 40)

    private fun trimmer(exportFails: Boolean = false): VideoTrimmer = mockk {
        coEvery { info(source) } returns info
        coEvery { frameRate(source) } returns 30f
        coEvery { filmstrip(source, any(), any()) } returns List(10) { i ->
            if (i % 2 == 0) Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888) else null
        }
        if (exportFails) {
            coEvery { export(any(), any(), any(), any(), any()) } throws IOException("encoder died")
        } else {
            coEvery { export(any(), any(), any(), any(), any()) } returns animation
        }
    }

    @Test
    fun choosingGifAndTrimmingExportsTheSelectedRange() {
        val trimmer = trimmer()
        val results = mutableListOf<TrimResult>()
        rule.setContent { AetherTheme { VideoTrimmerScreen(source, trimmer, VideoPreset.STANDARD, onDone = { results += it }) } }
        rule.waitForIdle()
        rule.onNodeWithText("0:20", substring = true).assertIsDisplayed()
        rule.onNodeWithText("با صدا").performClick()
        rule.onNodeWithText("بی‌صدا").performClick()

        val handles = rule.onNodeWithTag(TIMELINE_TAG)
        handles.performTouchInput { swipeRight(startX = left + 2f, endX = centerX - 20f) }
        handles.performTouchInput { swipeLeft(startX = right - 2f, endX = centerX + 20f) }
        rule.waitForIdle()

        rule.onNodeWithText("نگاره متحرک").performClick()
        rule.onNodeWithText("با صدا").assertDoesNotExist()
        rule.onNodeWithText("حلقه کم‌حجم").performClick()
        rule.onNodeWithText("نماهنگ").performClick()
        rule.onNodeWithText("نگاره متحرک").performClick()
        rule.onNodeWithText("تأیید").performClick()
        rule.waitForIdle()

        assertEquals(listOf<TrimResult>(animation), results)
        val range = slot<TrimRange>()
        coVerify { trimmer.export(source, capture(range), TrimOutput.GIF, any(), VideoPreset.STANDARD) }
        assertTrue(range.captured.startMs > 0)
        assertTrue(range.captured.endMs < 20_000)
    }

    @Test
    fun screenReaderMovesEachHandleAsASlider() {
        val trimmer = trimmer()
        rule.setContent { AetherTheme { VideoTrimmerScreen(source, trimmer, VideoPreset.STANDARD, onDone = {}) } }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("آغاز برش").performSemanticsAction(SemanticsActions.SetProgress) { it(0.25f) }
        rule.onNodeWithContentDescription("پایان برش").performSemanticsAction(SemanticsActions.SetProgress) { it(0.75f) }
        rule.waitForIdle()
        rule.onNodeWithText("نگاره متحرک").performClick()
        rule.onNodeWithText("تأیید").performClick()
        rule.waitForIdle()
        val range = slot<TrimRange>()
        coVerify { trimmer.export(source, capture(range), TrimOutput.GIF, any(), VideoPreset.STANDARD) }
        assertEquals(5_000L, range.captured.startMs)
        assertEquals(15_000L, range.captured.endMs)
    }

    @Test
    fun failedExportReenablesDone() {
        val results = mutableListOf<TrimResult>()
        rule.setContent {
            AetherTheme { VideoTrimmerScreen(source, trimmer(exportFails = true), VideoPreset.STANDARD, onDone = { results += it }) }
        }
        rule.waitForIdle()
        rule.onNodeWithText("تأیید").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("تأیید").assertIsDisplayed()
        assertTrue(results.isEmpty())
    }

    @Test
    fun unreadableVideoRendersNothing() {
        val trimmer = mockk<VideoTrimmer> {
            coEvery { info(source) } throws IOException("no track")
            coEvery { frameRate(source) } returns 0f
            coEvery { filmstrip(source, any(), any()) } returns emptyList()
        }
        rule.setContent { AetherTheme { VideoTrimmerScreen(source, trimmer, VideoPreset.STANDARD, onDone = {}) } }
        rule.waitForIdle()
        rule.onNodeWithText("تأیید").assertDoesNotExist()
    }
}
