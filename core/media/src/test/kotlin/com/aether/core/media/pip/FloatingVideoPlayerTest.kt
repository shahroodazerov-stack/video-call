package com.aether.core.media.pip

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.media3.datasource.FileDataSource
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.playback.AetherMediaDataSource
import io.mockk.every
import io.mockk.mockk
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FloatingVideoPlayerTest {

    @get:Rule
    val rule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val factory = mockk<AetherMediaDataSource.Factory> { every { createDataSource() } answers { FileDataSource() } }
    private val controller = FloatingPlayerController(context, factory)
    private val uri = Uri.fromFile(File(context.cacheDir, "clip.mp4"))

    @Test
    fun controllerTracksPopOutCornerPipAndClose() {
        rule.runOnIdle {
            controller.popOut(uri, "msg-1", positionMs = 1_000, aspect = 4f / 3f)
            assertEquals(uri, controller.state.value.uri)
            assertEquals(4f / 3f, controller.state.value.aspect)
            controller.moveTo(FloatingCorner.TOP_START)
            controller.onSystemPipChanged(true)
            controller.togglePlay()
            controller.positionMs()
            controller.close()
        }
        val state = controller.state.value
        assertFalse(state.isVisible)
        assertEquals(FloatingCorner.TOP_START, state.corner)
        assertNull(controller.player)
        assertEquals(0L, controller.positionMs())
        controller.togglePlay()
    }

    @Test
    fun dragSnapsToANewCorner() {
        rule.setContent { AetherTheme { FloatingVideoPlayer(controller, onExpand = {}) } }
        rule.runOnIdle { controller.popOut(uri, "msg-2", aspect = PORTRAIT) }
        rule.waitForIdle()
        val start = windowCenter()
        rule.onRoot().performTouchInput {
            down(start)
            repeat(10) { i -> moveTo(Offset(start.x - (i + 1) * 20f, start.y - (i + 1) * 60f)) }
            up()
        }
        rule.waitForIdle()
        assertNotEquals(FloatingCorner.BOTTOM_END, controller.state.value.corner)
        rule.runOnIdle { controller.close() }
    }

    @Test
    fun tappingTheWindowTogglesItsControls() {
        rule.setContent { AetherTheme { FloatingVideoPlayer(controller, onExpand = {}) } }
        rule.runOnIdle { controller.popOut(uri, "msg-4", aspect = PORTRAIT) }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("بستن نماهنگ").assertDoesNotExist()
        val root = rule.onRoot().fetchSemanticsNode().size
        val (w, h) = FloatingWindowMath.size(PORTRAIT, root.width.toFloat())
        val margin = with(rule.density) { 12.dp.toPx() }
        val window = FloatingWindowMath.anchor(
            FloatingCorner.BOTTOM_END, w, h, root.width.toFloat(), root.height.toFloat(), margin, 0f, 0f,
        )
        rule.onRoot().performTouchInput { click(Offset(window.left + w / 2, window.top + h / 4)) }
        rule.onNodeWithContentDescription("بستن نماهنگ").assertExists()
        rule.runOnIdle { controller.close() }
    }

    @Test
    fun inRtlTheEndCornerIsOnTheLeft() {
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                AetherTheme { FloatingVideoPlayer(controller, onExpand = {}) }
            }
        }
        rule.runOnIdle { controller.popOut(uri, "msg-5", aspect = PORTRAIT) }
        rule.waitForIdle()
        val root = rule.onRoot().fetchSemanticsNode().size
        val (w, h) = FloatingWindowMath.size(PORTRAIT, root.width.toFloat())
        val margin = with(rule.density) { 12.dp.toPx() }
        val top = root.height - h - margin
        rule.onRoot().performTouchInput { click(Offset(margin + w / 2, top + h / 4)) }
        rule.onNodeWithContentDescription("بستن نماهنگ").assertExists()
        rule.runOnIdle { controller.close() }
    }

    @Test
    fun systemPipShowsOnlyTheVideoSurface() {
        rule.setContent { AetherTheme { FloatingVideoPlayer(controller, onExpand = {}) } }
        rule.runOnIdle {
            controller.popOut(uri, "msg-3")
            controller.onSystemPipChanged(true)
        }
        rule.waitForIdle()
        rule.onRoot().performTouchInput { click(center) }
        rule.onNodeWithContentDescription("بستن نماهنگ").assertDoesNotExist()
        rule.runOnIdle { controller.close() }
    }

    private companion object {
        const val PORTRAIT = 0.6f
    }

    /** Center of the floating window, which rests in the bottom-end corner by default. */
    private fun windowCenter(): Offset {
        val root = rule.onRoot().fetchSemanticsNode().size
        val (w, h) = FloatingWindowMath.size(controller.state.value.aspect, root.width.toFloat())
        return Offset(root.width - w / 2 - 40f, root.height - h / 2 - 60f)
    }
}
