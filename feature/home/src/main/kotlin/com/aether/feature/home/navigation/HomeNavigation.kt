package com.aether.feature.home.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.home.HomeRoute
import com.aether.feature.home.archived.ArchivedRoute
import com.aether.feature.home.requests.RequestsRoute
import com.aether.feature.home.search.SearchRoute
import com.aether.feature.home.ui.HomeActions

/** Registers `:feature:home` destinations; every exit is a typed [AetherDestination] routed by `:app`. */
fun NavGraphBuilder.homeGraph(navigator: AetherNavigator) {
    composable<AetherDestination.Home> {
        HomeRoute(
            HomeActions(
                onOpenChat = { navigator.navigate(AetherDestination.Chat(it)) },
                onSearch = { navigator.navigate(AetherDestination.Search()) },
                onAddContact = { navigator.navigate(AetherDestination.AddContact) },
                onSettings = { navigator.navigate(AetherDestination.Settings) },
                onMyStory = { navigator.navigate(AetherDestination.StoryCreator) },
                onOpenStory = { navigator.navigate(AetherDestination.StoryViewer(it)) },
                onArchived = { navigator.navigate(AetherDestination.Archived) },
                onNewChat = { navigator.navigate(AetherDestination.NewChat) },
                onNewGroup = { navigator.navigate(AetherDestination.CreateGroup) },
                onNewBroadcast = { navigator.navigate(AetherDestination.BroadcastList()) },
                onStarred = { navigator.navigate(AetherDestination.StarredMessages) },
                onLinkedDevices = { navigator.navigate(AetherDestination.LinkedDevices) },
                onNewChannel = { navigator.navigate(AetherDestination.CreateChannel) },
                onNewCommunity = { navigator.navigate(AetherDestination.Communities) },
                onCalls = { navigator.navigate(AetherDestination.CallHistory) },
                onRequests = { navigator.navigate(AetherDestination.MessageRequests) },
                onAllStories = { navigator.navigate(AetherDestination.Stories) },
            ),
        )
    }
    composable<AetherDestination.Search> {
        SearchRoute(
            onBack = navigator::back,
            onOpenChat = { chat, message -> navigator.navigate(AetherDestination.Chat(chat, focusMessageId = message)) },
            onOpenPerson = { user, chat ->
                navigator.navigate(chat?.let { AetherDestination.Chat(it) } ?: AetherDestination.ContactInfo(user))
            },
        )
    }
    composable<AetherDestination.MessageRequests> {
        RequestsRoute(onOpenChat = { navigator.navigate(AetherDestination.Chat(it)) }, onBack = navigator::back)
    }
    composable<AetherDestination.Archived> {
        ArchivedRoute(onOpenChat = { navigator.navigate(AetherDestination.Chat(it)) }, onBack = navigator::back)
    }
}
