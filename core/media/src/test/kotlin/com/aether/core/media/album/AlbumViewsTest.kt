package com.aether.core.media.album

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.thumbnail.ThumbnailLoader
import io.mockk.coEvery
import io.mockk.mockk
import java.util.Base64
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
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
class AlbumViewsTest {

    @get:Rule
    val rule = createComposeRule()

    private val thumbnails = mockk<ThumbnailLoader> {
        coEvery { load(any(), any(), any()) } returns Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    }
    private val hash = ThumbHashBytes(Base64.getDecoder().decode("4PcFnJqIiIiAiIeHeHeAhweoiA=="))

    private val items = persistentListOf(
        AlbumItem("a", 1.5f, isVideo = false, localUri = Uri.parse("file:///a.jpg"), description = "Photo 1"),
        AlbumItem("b", 0.75f, isVideo = true, thumbHash = hash, durationMs = 75_000, progress = 0.4f, description = "Video 2"),
        AlbumItem("c", 1f, isVideo = false, thumbHash = hash, description = "Photo 3"),
    )

    @Test
    fun mosaicOpensTilesCancelsTransfersAndShowsCaption() {
        val opened = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        rule.setContent {
            AetherTheme {
                AlbumMosaic(items, thumbnails, onOpen = { opened += it }, caption = "Trip", onCancelTransfer = { cancelled += it })
            }
        }
        rule.onNodeWithText("Trip").assertIsDisplayed()
        rule.onNodeWithText("1:15").assertDoesNotExist()
        rule.onNodeWithContentDescription("Photo 3").performClick()
        rule.onNodeWithContentDescription("Photo 1").performClick()
        rule.onNodeWithContentDescription("Video 2").performTouchInput { click(center) }
        assertEquals(listOf(2, 0), opened)
        assertEquals(listOf(1), cancelled)
    }

    @Test
    fun aVideoShowsItsLengthOnceItHasArrived() {
        val arrived = items.map { it.copy(progress = null) }.toImmutableList()
        rule.setContent { AetherTheme { AlbumMosaic(arrived, thumbnails, onOpen = {}) } }
        rule.onNodeWithText("1:15").assertIsDisplayed()
    }

    @Test
    fun mosaicLaysOutAllTilesInRtl() {
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                AetherTheme { AlbumMosaic(items, thumbnails, onOpen = {}) }
            }
        }
        listOf("Photo 1", "Video 2", "Photo 3").forEach { rule.onNodeWithContentDescription(it).assertIsDisplayed() }
        // The first tile sits at the start edge, which in RTL is the right-hand side.
        val width = rule.onRoot().fetchSemanticsNode().size.width.toFloat()
        val first = rule.onNodeWithContentDescription("Photo 1").fetchSemanticsNode().boundsInRoot
        assertEquals(width, first.right, 1f)
        assertTrue("first tile starts at ${first.left}", first.left > 0f)
    }

    @Test
    fun mosaicStartsAtTheLeftInLtr() {
        rule.setContent { AetherTheme { AlbumMosaic(items, thumbnails, onOpen = {}) } }
        assertEquals(0f, rule.onNodeWithContentDescription("Photo 1").fetchSemanticsNode().boundsInRoot.left, 1f)
    }

    @Test
    fun lightboxSwipesToTheNextItemWhenNotZoomed() {
        rule.setContent {
            AetherTheme { AlbumLightbox(items, initialIndex = 0, thumbnails = thumbnails, onPlayVideo = {}, onDismiss = {}) }
        }
        rule.onNodeWithText("1 / 3").assertIsDisplayed()
        rule.onRoot().performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithText("2 / 3").assertIsDisplayed()
    }

    @Test
    fun lightboxPagesZoomsAndDismisses() {
        var dismissed = 0
        val played = mutableListOf<Int>()
        rule.setContent {
            AetherTheme {
                AlbumLightbox(items, initialIndex = 0, thumbnails = thumbnails, onPlayVideo = { played += it }, onDismiss = { dismissed++ })
            }
        }
        rule.onNodeWithText("1 / 3").assertIsDisplayed()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        rule.waitForIdle()
        rule.onNodeWithText("2 / 3").assertIsDisplayed()
        rule.onRoot().performTouchInput { click(center) }
        // Double-tap away from the play button zooms in, pinching zooms further, a second double-tap resets.
        val spot = Offset(0f, 120f)
        rule.onRoot().performTouchInput { doubleClick(center + spot) }
        rule.waitForIdle()
        rule.onRoot().performTouchInput {
            pinch(center - Offset(20f, 0f), center - Offset(60f, 0f), center + Offset(20f, 0f), center + Offset(60f, 0f))
        }
        rule.waitForIdle()
        rule.onRoot().performTouchInput { doubleClick(center + spot) }
        rule.waitForIdle()
        rule.onNodeWithText("2 / 3").assertIsDisplayed()
        rule.onRoot().performTouchInput { click(topRight + Offset(-40f, 40f)) }
        rule.waitForIdle()
        assertEquals(listOf(1), played)
        assertEquals(1, dismissed)
    }

    @Test
    fun progressRingCancels() {
        var cancels = 0
        rule.setContent { AetherTheme { ProgressRing(0.6f, onCancel = { cancels++ }) } }
        rule.onRoot().performTouchInput { click(center) }
        assertEquals(1, cancels)
    }
}
