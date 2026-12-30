package com.aether.core.media.editor

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.image.BitmapLoader
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.TestDispatchers
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditorScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val png: ByteArray = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).run {
        eraseColor(Color.rgb(40, 120, 200))
        ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private val renderer = PhotoEditorRenderer(
        BitmapLoader { ByteArrayInputStream(png) },
        MediaWorkspace(File("build/tmp/editor-screen-files"), File("build/tmp/editor-screen-cache")),
        TestDispatchers(),
    )

    private var done: EditorDocument? = null
    private var cancelled = 0

    private fun launch() {
        rule.setContent {
            AetherTheme {
                PhotoEditorScreen(
                    source = Uri.parse("content://media/photo/1"),
                    renderer = renderer,
                    onDone = { done = it },
                    onCancel = { cancelled++ },
                )
            }
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
    }

    @Test
    fun drawingAStrokeAndPressingDoneDeliversTheDocument() {
        launch()
        rule.onNodeWithText("قلم").assertIsDisplayed()
        rule.onRoot().performTouchInput {
            swipe(Offset(centerX - 60f, centerY - 20f), Offset(centerX + 60f, centerY + 20f), durationMillis = 200)
        }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("تأیید").performClick()
        val doc = checkNotNull(done)
        assertTrue(doc.layers.single() is EditorLayer.Stroke)
        assertEquals(BrushKind.PEN, (doc.layers.single() as EditorLayer.Stroke).kind)

        rule.onNodeWithContentDescription("لغو").performClick()
        assertEquals(1, cancelled)
    }

    @Test
    fun stampsAddLayersThatCanBeUndoneAndRedone() {
        launch()
        rule.onNodeWithText("شکلک").performScrollTo().performClick()
        rule.onNodeWithText(PhotoEditorState.STAMPS.first()).performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("واگرد").performClick()
        rule.onNodeWithContentDescription("تأیید").performClick()
        assertTrue(checkNotNull(done).layers.isEmpty())

        rule.onNodeWithContentDescription("ازنو").performClick()
        rule.onNodeWithContentDescription("تأیید").performClick()
        assertTrue(checkNotNull(done).layers.single() is EditorLayer.Stamp)

        // Dragging the stamp moves it instead of drawing.
        rule.onRoot().performTouchInput { swipe(center, Offset(centerX + 40f, centerY), durationMillis = 200) }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("تأیید").performClick()
        assertTrue(checkNotNull(done).layers.single() is EditorLayer.Stamp)
    }

    @Test
    fun cropToolRotatesAppliesAspectAndDragsTheFrame() {
        launch()
        rule.onNodeWithText("برش").performClick()
        rule.onNodeWithText("چرخش").performClick()
        rule.onNodeWithText("1:1").performScrollTo().performClick()
        rule.onNodeWithText("آزاد").performScrollTo().performClick()
        rule.onNodeWithText("اصلی").assertExists()
        rule.onRoot().performTouchInput { swipe(center, Offset(centerX + 30f, centerY + 30f), durationMillis = 200) }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("تأیید").performClick()
        val doc = checkNotNull(done)
        assertEquals(1, doc.rotationQuarterTurns)
        assertEquals(AspectPreset.FREE, doc.aspect)
    }

    @Test
    fun textToolCommitsTypedText() {
        launch()
        rule.onNodeWithText("برجسته‌ساز").performScrollTo().performClick()
        rule.onNodeWithText("تار کردن چهره‌ها").performScrollTo().performClick()
        rule.onRoot().performTouchInput {
            swipe(Offset(centerX - 40f, centerY), Offset(centerX + 40f, centerY), durationMillis = 200)
        }
        rule.onNodeWithText("شطرنجی کردن").performScrollTo().performClick()
        rule.onNodeWithText("متن").performScrollTo().performClick()
        rule.onNodeWithText("چیزی بنویسید").assertIsDisplayed()
        rule.onNode(hasSetTextAction()).performTextInput("hello")
        rule.onNodeWithText("تأیید").performClick()
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("تأیید").performClick()
        val layers = checkNotNull(done).layers
        assertEquals("hello", (layers.last() as EditorLayer.Text).text)
        assertEquals(BrushKind.BLUR, (layers.first() as EditorLayer.Stroke).kind)
    }
}
