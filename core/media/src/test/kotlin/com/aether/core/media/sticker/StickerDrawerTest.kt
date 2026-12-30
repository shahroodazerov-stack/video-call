package com.aether.core.media.sticker

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.theme.AetherTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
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
class StickerDrawerTest {

    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val images by lazy { StickerImageLoader(ApplicationProvider.getApplicationContext()) }

    private fun sticker(id: String, emoji: String, format: StickerFormat = StickerFormat.WEBP) =
        Sticker(id, "pack", emoji, File(tmp.root, "$id.webp"), format)

    private fun gif(id: String) = GifResult(id, "gif $id", "https://proxy/p/$id", 100, 50, "https://proxy/s/$id", "video/mp4", 1000)

    private val recents by lazy { persistentListOf(sticker("r1", "😀"), sticker("r2", "", StickerFormat.LOTTIE)) }
    private val pack by lazy { StickerPack("pack", "Cats", "me", persistentListOf(sticker("p1", "🐱"))) }

    private val picked = mutableListOf<Sticker>()
    private val favorited = mutableListOf<Sticker>()
    private val gifsPicked = mutableListOf<GifResult>()
    private var creates = 0

    private fun show(gifs: GifSearchClient) {
        val state = StickerLibraryState(recents, persistentListOf(), persistentListOf(pack))
        rule.setContent {
            AetherTheme {
                StickerDrawer(
                    state = state,
                    images = images,
                    gifs = gifs,
                    onSticker = { picked += it },
                    onToggleFavorite = { favorited += it },
                    onGif = { gifsPicked += it },
                    onCreateFromPhoto = { creates++ },
                )
            }
        }
    }

    @Test
    fun recentsPacksAndFavoritesTabsRouteTapsAndLongPresses() {
        show(mockk { every { isEnabled } returns false })
        rule.onNodeWithText("متحرک‌ها").assertDoesNotExist()
        rule.onNodeWithContentDescription("😀").performClick()
        rule.onNodeWithContentDescription("برچسب").performTouchInput { longClick() }
        assertEquals(listOf("r1"), picked.map { it.id })
        assertEquals(listOf("r2"), favorited.map { it.id })

        rule.onNodeWithText("برگزیده‌ها").performClick()
        rule.onNodeWithText("هنوز موردی وجود ندارد").assertIsDisplayed()

        rule.onNodeWithText("Cats").performClick()
        rule.onNodeWithContentDescription("🐱").performClick()
        assertEquals("p1", picked.last().id)

        rule.onNodeWithText("ساخت از نگاره").performClick()
        assertEquals(1, creates)
    }

    @Test
    fun gifTabLoadsFeaturedThenSearchesAndPicks() {
        val previewFile = tmp.newFile("preview.gif")
        val gifs = mockk<GifSearchClient> {
            every { isEnabled } returns true
            coEvery { featured(null, any()) } returns GifPage(listOf(gif("f1"), gif("f2")).toImmutableList(), "next")
            coEvery { featured("next", any()) } returns GifPage(listOf(gif("f3")).toImmutableList(), null)
            coEvery { search("cat", null, any()) } returns GifPage(listOf(gif("c1")).toImmutableList(), null)
            coEvery { preview(match { it.id == "f2" }) } throws IOException("offline")
            coEvery { preview(match { it.id != "f2" }) } returns previewFile
        }
        show(gifs)
        rule.onNodeWithText("متحرک‌ها").performClick()
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        rule.onNodeWithText("جستجوی نگاره‌های متحرک").assertIsDisplayed()
        rule.waitUntil(5_000) { rule.onAllNodesWithContentDescription("gif f3").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("gif f1").performClick()

        rule.onNode(hasSetTextAction()).performTextInput("cat")
        rule.mainClock.advanceTimeBy(400)
        rule.waitUntil(5_000) { rule.onAllNodesWithContentDescription("gif c1").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("gif c1").performClick()
        assertEquals(listOf("f1", "c1"), gifsPicked.map { it.id })
        coVerify { gifs.search("cat", null, any()) }
    }

    @Test
    fun gifSearchFailureKeepsDrawerUsable() {
        val gifs = mockk<GifSearchClient> {
            every { isEnabled } returns true
            coEvery { featured(any(), any()) } throws IOException("proxy down")
        }
        show(gifs)
        rule.onNodeWithText("متحرک‌ها").performClick()
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        rule.onNodeWithText("جستجوی نگاره‌های متحرک").assertIsDisplayed()
        rule.onNodeWithText("اخیر").performClick()
        rule.onNodeWithContentDescription("😀").assertIsDisplayed()
    }
}
