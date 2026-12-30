package com.aether.feature.stories.testing

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherWallpaper
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.feature.stories.common.StoryCardStyle
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.creator.StudioContactUi
import com.aether.feature.stories.hub.StoriesHubUiState
import com.aether.feature.stories.hub.StoryAuthorUi
import com.aether.feature.stories.viewer.SlideKind
import com.aether.feature.stories.viewer.StorySlideUi
import com.aether.feature.stories.viewer.StoryViewerRowUi
import com.aether.feature.stories.viewer.StoryViewerUiState
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Snapshot matrix shared by every stories screen: light, dark, right-to-left and 200 % font scale. */
enum class StoriesVariant(val palette: AetherPalette, val rtl: Boolean, val fontScale: Float) {
    Light(AetherPalette.PorcelainStudio, false, 1f),
    Dark(AetherPalette.ObsidianVelvet, false, 1f),
    Rtl(AetherPalette.PorcelainStudio, true, 1f),
    FontScale200(AetherPalette.ObsidianVelvet, false, 2f),
}

private const val ROOT = "snapshot-root"
private const val SETTLE_MILLIS = 2_000L

/** Theme + static wallpaper wrapper so Compose reaches idle under test. */
@Composable
fun StoriesUnderTest(variant: StoriesVariant = StoriesVariant.Dark, content: @Composable () -> Unit) {
    VariantEnvironment(variant) {
        AetherTheme(palette = variant.palette) {
            CompositionLocalProvider(LocalAetherWallpaper provides WallpaperSettings(lowPower = true)) {
                Box(Modifier.testTag(ROOT).fillMaxSize().background(AetherTheme.colors.canvas)) { content() }
            }
        }
    }
}

/** Renders [content] under [variant], lets animations settle, and records a golden at [path]. */
fun ComposeContentTestRule.captureVariant(variant: StoriesVariant, path: String, content: @Composable () -> Unit) {
    mainClock.autoAdvance = false
    setContent { StoriesUnderTest(variant, content) }
    mainClock.advanceTimeBy(SETTLE_MILLIS)
    waitForIdle()
    onNodeWithTag(ROOT).captureRoboImage(path)
}

@Composable
private fun VariantEnvironment(variant: StoriesVariant, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val baseDensity = LocalDensity.current
    val density = Density(baseDensity.density, baseDensity.fontScale * variant.fontScale)
    if (!variant.rtl) {
        CompositionLocalProvider(LocalDensity provides density, content = content)
        return
    }
    val localized = remember(baseConfiguration) {
        val config = Configuration(baseConfiguration).apply { setLayoutDirection(Locale.forLanguageTag("fa-IR")) }
        baseContext.createConfigurationContext(config) to config
    }
    CompositionLocalProvider(
        LocalContext provides localized.first,
        LocalConfiguration provides localized.second,
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalDensity provides density,
        content = content,
    )
}

/** Deterministic sample stories shared by the screen tests. */
object StorySamples {
    val names = listOf("Amara Okafor", "Björn Lindqvist", "Chen Wei", "Dalia Haddad")

    fun userId(index: Int): String = "01J9Z3K4M5N6P7Q8R9S0T1V2" + ('A' + index) + "Z"

    fun storyId(index: Int): String = "01J9Z3K4M5N6P7Q8R9S0T1V3" + ('A' + index) + "Z"

    fun avatar(index: Int, ring: StoryRingState = StoryRingState.None) = AvatarUiModel(userId(index), names[index], story = ring)

    fun textSlide(
        index: Int,
        text: String,
        gradient: StoryGradient = StoryGradient.Aurora,
        font: StoryFont = StoryFont.Modern,
    ) = StorySlideUi(
        id = storyId(index),
        kind = SlideKind.TextCard,
        text = text,
        style = StoryCardStyle(font, gradient.colors),
        imagePath = null,
        isPreview = false,
        thumbHash = null,
        minutesAgo = 42,
        durationMs = 5_000,
        viewCount = 3,
    )

    fun photoSlide(index: Int) = textSlide(index, "").copy(kind = SlideKind.Image, text = "Sunset over the Tagus")

    fun viewer(own: Boolean = false, index: Int = 0, paused: Boolean = true) = StoryViewerUiState(
        loading = false,
        authorId = userId(0),
        author = avatar(0),
        isOwn = own,
        slides = persistentListOf(
            textSlide(0, "Landed in Lisbon. Pastéis de nata at 7am, no regrets."),
            textSlide(1, "Tram 28 is a rollercoaster", StoryGradient.Ember, StoryFont.Serif),
            photoSlide(2),
        ),
        index = index,
        paused = paused,
    )

    fun ownWithViewers() = viewer(own = true).copy(
        showingViewers = true,
        viewers = names.drop(1).mapIndexed { i, name ->
            StoryViewerRowUi(userId(i + 1), name, avatar(i + 1), minutesAgo = (i * 7).toLong(), reaction = if (i == 0) "🔥" else null)
        }.toImmutableList(),
    )

    fun studioContacts() = names.indices.map { StudioContactUi(userId(it), avatar(it)) }.toImmutableList()

    fun hub() = StoriesHubUiState(
        loading = false,
        mine = StoryAuthorUi(userId(3), "You", avatar(3, StoryRingState.Seen), isSelf = true, unseen = 0, latestMinutesAgo = 12),
        others = persistentListOf(
            StoryAuthorUi(userId(0), names[0], avatar(0, StoryRingState.Unseen), isSelf = false, unseen = 3, latestMinutesAgo = 5),
            StoryAuthorUi(userId(1), names[1], avatar(1, StoryRingState.Unseen), isSelf = false, unseen = 1, latestMinutesAgo = 95),
            StoryAuthorUi(userId(2), names[2], avatar(2, StoryRingState.Seen), isSelf = false, unseen = 0, latestMinutesAgo = 600),
        ),
    )
}
