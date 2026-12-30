package com.aether.core.media.gallery

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.sheet.AetherSheetState
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.image.ImageSendQuality
import com.aether.core.media.network.MediaNetworkProfile
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.network.MediaNetworkState
import com.aether.core.media.thumbnail.ThumbnailLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GallerySheetTest {

    @get:Rule
    val rule = createComposeRule()

    private val items = listOf(
        GalleryItem(Uri.parse("content://media/1"), false, 4000, 3000, 2_000_000, 0, 10, "image/jpeg"),
        GalleryItem(Uri.parse("content://media/2"), false, 1000, 1000, 300_000, 0, 9, "image/png"),
        GalleryItem(Uri.parse("content://media/3"), true, 1920, 1080, 9_000_000, 12_000, 8, "video/mp4"),
    )

    private val gallery = mockk<MediaStoreGallery> {
        coEvery { page(any(), any()) } returns items
        every { changes() } returns emptyFlow()
    }
    private val thumbnails = mockk<ThumbnailLoader> {
        coEvery { load(any(), any(), any()) } returns Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
    }
    private val network = object : MediaNetworkProfileSource {
        override val state: StateFlow<MediaNetworkState> = MutableStateFlow(MediaNetworkState(MediaNetworkProfile.SURVIVAL_2G))
    }
    private val sent = mutableListOf<GallerySelection>()

    private fun grant(vararg permissions: String) {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(*permissions)
    }

    private fun show(captions: Boolean = false) {
        rule.setContent {
            AetherTheme {
                GalleryPickerSheet(
                    state = AetherSheetState(SheetDetent.Expanded, persistentListOf(SheetDetent.Hidden, SheetDetent.Expanded)),
                    gallery = gallery,
                    thumbnails = thumbnails,
                    network = network,
                    onSend = { sent += it },
                    onDismiss = {},
                    captions = captions,
                )
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun fullAccessShowsGridAndSendsNumberedSelectionWithHdToggle() {
        grant(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        show()
        rule.onNodeWithText("نگارخانه").assertIsDisplayed()
        rule.onNodeWithText("همه نگاره‌ها").assertIsDisplayed()
        rule.onNodeWithContentDescription("نماهنگ، 0:12", substring = true).assertIsDisplayed()

        rule.onAllNodesWithContentDescription("نگاره، ", substring = true)[1].performClick()
        rule.onNodeWithContentDescription("نماهنگ، 0:12", substring = true).performClick()
        rule.onNodeWithText("1").assertIsDisplayed()
        rule.onNodeWithText("2").assertIsDisplayed()
        rule.onNodeWithText("ارسال 2 مورد").assertIsDisplayed()
        rule.onAllNodesWithText("نسل دوم", substring = true)[0].assertIsDisplayed()

        // Deselect and reselect, then flip HD on and send.
        rule.onAllNodesWithContentDescription("نگاره، ", substring = true)[1].performClick()
        rule.onNodeWithText("ارسال 1 مورد").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("نگاره، ", substring = true)[0].performClick()
        rule.onNodeWithText("کیفیت بالا").performClick()
        rule.onNodeWithText("ارسال 2 مورد").performClick()

        val selection = sent.single()
        assertEquals(ImageSendQuality.HD, selection.quality)
        assertEquals(listOf(items[2].uri, items[0].uri), selection.uris)
    }

    @Test
    fun captionGoesOutWithTheSelection() {
        grant(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        show(captions = true)
        rule.onNodeWithContentDescription("افزودن شرح").assertDoesNotExist()
        rule.onAllNodesWithContentDescription("نگاره، ", substring = true)[0].performClick()
        rule.onNodeWithContentDescription("افزودن شرح").performTextInput(" At the lake ")
        rule.onNodeWithText("ارسال 1 مورد").performClick()
        assertEquals("At the lake", sent.single().caption)
    }

    @Test
    fun partialAccessOffersToSelectMorePhotos() {
        grant(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        show()
        rule.onNodeWithText("انتخاب نگاره‌های بیشتر").assertIsDisplayed().performClick()
        rule.onAllNodesWithContentDescription("نگاره، ", substring = true)[0].assertIsDisplayed()
    }

    @Test
    fun noAccessShowsPermissionPrompt() {
        show()
        rule.onNodeWithText("برای نمایش نگاره‌های اخیر در اینجا دسترسی بدهید").assertIsDisplayed()
        rule.onNodeWithText("اجازه دادن").performClick()
        rule.onNodeWithText("همه نگاره‌ها").performClick()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun permissionSetsDependOnSdk() {
        assertEquals(3, GalleryPermissions.required(34).size)
        assertEquals(2, GalleryPermissions.required(33).size)
        assertEquals(listOf(Manifest.permission.READ_EXTERNAL_STORAGE), GalleryPermissions.required(30).toList())
    }
}
