package com.aether.feature.stories.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.stories.creator.StoryCreatorRoute
import com.aether.feature.stories.hub.StoriesHubRoute
import com.aether.feature.stories.viewer.StoryViewerRoute

/**
 * Registers every `:feature:stories` destination. The Home story halo strip reaches [AetherDestination.StoryViewer] and
 * [AetherDestination.StoryCreator] through the navigator; replies open [AetherDestination.Chat].
 */
fun NavGraphBuilder.storiesGraph(navigator: AetherNavigator) {
    composable<AetherDestination.Stories> {
        StoriesHubRoute(
            onOpen = { navigator.navigate(AetherDestination.StoryViewer(it)) },
            onCreate = { navigator.navigate(AetherDestination.StoryCreator) },
            onBack = navigator::back,
        )
    }
    composable<AetherDestination.StoryCreator> {
        StoryCreatorRoute(onClose = navigator::back)
    }
    composable<AetherDestination.StoryViewer> {
        StoryViewerRoute(
            onClose = navigator::back,
            onOpenChat = { navigator.navigate(AetherDestination.Chat(it)) },
            onReport = { navigator.navigate(AetherDestination.Report(it)) },
        )
    }
}
