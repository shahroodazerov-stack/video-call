package com.aether.feature.stories.screenshots

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.creator.AudienceListEditorUi
import com.aether.feature.stories.creator.CreatorMode
import com.aether.feature.stories.creator.StoryCreatorActions
import com.aether.feature.stories.creator.StoryCreatorScreen
import com.aether.feature.stories.creator.StoryCreatorUiState
import com.aether.feature.stories.creator.StudioContactUi
import com.aether.feature.stories.hub.StoriesHubScreen
import com.aether.feature.stories.hub.StoriesHubUiState
import com.aether.feature.stories.hub.StoryAuthorUi
import com.aether.feature.stories.testing.StoriesVariant
import com.aether.feature.stories.testing.StorySamples
import com.aether.feature.stories.testing.captureVariant
import com.aether.feature.stories.viewer.SlideKind
import com.aether.feature.stories.viewer.StoryViewerActions
import com.aether.feature.stories.viewer.StoryViewerRowUi
import com.aether.feature.stories.viewer.StoryViewerScreen
import com.aether.feature.stories.viewer.StoryViewerUiState
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private object PersianStoryFixtures {
    private val names = listOf("سارا امینی", "نگار بهرامی", "آرش نادری", "دارا کریمی")

    private fun avatar(index: Int, ring: StoryRingState = StoryRingState.None) =
        AvatarUiModel(StorySamples.userId(index), names[index], story = ring)

    fun viewer(own: Boolean = false, index: Int = 0) = StoryViewerUiState(
        loading = false,
        authorId = StorySamples.userId(0),
        author = avatar(0),
        isOwn = own,
        slides = persistentListOf(
            StorySamples.textSlide(0, "صبح بخیر، روز آرامی داشته باشید"),
            StorySamples.textSlide(1, "غروب دل‌انگیز کوهستان در پاییز", StoryGradient.Pomegranate, StoryFont.Serif),
            StorySamples.textSlide(2, "").copy(kind = SlideKind.Image, text = "غروب کنار دریا"),
        ),
        index = index,
        paused = true,
    )

    fun ownWithViewers() = viewer(own = true).copy(
        showingViewers = true,
        viewers = names.drop(1).mapIndexed { i, name ->
            StoryViewerRowUi(
                StorySamples.userId(i + 1),
                name,
                avatar(i + 1),
                minutesAgo = (i * 7).toLong(),
                reaction = if (i == 0) "🔥" else null,
            )
        }.toImmutableList(),
    )

    fun studioContacts() = names.indices.map { StudioContactUi(StorySamples.userId(it), avatar(it)) }.toImmutableList()

    fun hub() = StoriesHubUiState(
        loading = false,
        mine = StoryAuthorUi(
            StorySamples.userId(3),
            "شما",
            avatar(3, StoryRingState.Seen),
            isSelf = true,
            unseen = 0,
            latestMinutesAgo = 12,
        ),
        others = persistentListOf(
            StoryAuthorUi(
                StorySamples.userId(0),
                names[0],
                avatar(0, StoryRingState.Unseen),
                isSelf = false,
                unseen = 3,
                latestMinutesAgo = 5,
            ),
            StoryAuthorUi(
                StorySamples.userId(1),
                names[1],
                avatar(1, StoryRingState.Unseen),
                isSelf = false,
                unseen = 1,
                latestMinutesAgo = 95,
            ),
            StoryAuthorUi(
                StorySamples.userId(2),
                names[2],
                avatar(2, StoryRingState.Seen),
                isSelf = false,
                unseen = 0,
                latestMinutesAgo = 600,
            ),
        ),
    )
}

/** Screens covered by the `:feature:stories` goldens. */
enum class StoriesScenario {
    Hub,
    ViewerText,
    ViewerReplying,
    ViewerPendingMedia,
    ViewerOwnViewers,
    StudioText,
    StudioPhotoSource,
    StudioAudience,
    StudioCloseFriends,
}

/**
 * Golden screenshots of the stories feature (light, dark, right-to-left, 200 % font). Record with
 * `./gradlew :feature:stories:recordRoborazziDebug`, verify with `:feature:stories:verifyRoborazziDebug`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class StoriesScreenshotTest(private val scenario: StoriesScenario, private val variant: StoriesVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() {
        rule.captureVariant(variant, "src/test/snapshots/stories/${variant.name}/${scenario.name}.png") {
            PersianRtl { Scenario(scenario) }
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> =
            StoriesScenario.entries.flatMap { scenario -> StoriesVariant.entries.map { arrayOf(scenario, it) } }
    }
}

@Composable
private fun PersianRtl(content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val locale = Locale.forLanguageTag("fa-IR")
    val localized = remember(baseConfiguration) {
        val config = Configuration(baseConfiguration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        baseContext.createConfigurationContext(config) to config
    }
    CompositionLocalProvider(
        LocalContext provides localized.first,
        LocalConfiguration provides localized.second,
        LocalLayoutDirection provides LayoutDirection.Rtl,
        content = content,
    )
}

@Composable
private fun Scenario(scenario: StoriesScenario) {
    when (scenario) {
        StoriesScenario.Hub -> StoriesHubScreen(PersianStoryFixtures.hub(), onOpen = {}, onCreate = {}, onBack = {})
        StoriesScenario.ViewerText -> StoryViewerScreen(PersianStoryFixtures.viewer(index = 1), StoryViewerActions())
        StoriesScenario.ViewerReplying -> StoryViewerScreen(PersianStoryFixtures.viewer().copy(replying = true), StoryViewerActions())
        StoriesScenario.ViewerPendingMedia -> StoryViewerScreen(PersianStoryFixtures.viewer(index = 2), StoryViewerActions())
        StoriesScenario.ViewerOwnViewers -> StoryViewerScreen(PersianStoryFixtures.ownWithViewers(), StoryViewerActions())
        StoriesScenario.StudioText -> StoryCreatorScreen(
            StoryCreatorUiState(text = "غروب طلایی در کوهستان", font = StoryFont.Serif, gradient = StoryGradient.Pomegranate),
            StoryCreatorActions(),
        )
        StoriesScenario.StudioPhotoSource -> StoryCreatorScreen(StoryCreatorUiState(mode = CreatorMode.Photo), StoryCreatorActions())
        StoriesScenario.StudioAudience -> StoryCreatorScreen(
            StoryCreatorUiState(
                text = "س",
                choosingAudience = true,
                audience = StoryAudience.CLOSE_FRIENDS,
                closeFriendsCount = 4,
                exceptCount = 1,
            ),
            StoryCreatorActions(),
        )
        StoriesScenario.StudioCloseFriends -> StoryCreatorScreen(
            StoryCreatorUiState(
                choosingAudience = true,
                editingList = AudienceListEditorUi(
                    AudienceListType.CLOSE_FRIENDS,
                    PersianStoryFixtures.studioContacts(),
                    persistentSetOf(StorySamples.userId(0), StorySamples.userId(2)),
                ),
            ),
            StoryCreatorActions(),
        )
    }
}
