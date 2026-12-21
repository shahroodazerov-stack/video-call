package com.aether.feature.chat.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.chat.conversation.ConversationRoute
import com.aether.feature.chat.forward.ForwardRoute
import com.aether.feature.chat.info.ContactInfoRoute
import com.aether.feature.chat.info.SafetyNumberRoute
import com.aether.feature.chat.info.SharedMediaRoute
import com.aether.feature.chat.media.viewer.MediaViewerRoute
import com.aether.feature.chat.scheduled.ScheduledRoute
import com.aether.feature.chat.starred.StarredRoute
import com.aether.feature.chat.theme.ChatThemed
import com.aether.feature.chat.thread.ThreadRoute

/**
 * Registers every `:feature:chat` destination (Phases 089–109). `:app` calls this inside its `NavHost`; targets owned
 * by other features (calls, camera, group info, appearance and notification settings) are routed
 * through [navigator].
 */
fun NavGraphBuilder.chatGraph(navigator: AetherNavigator) {
    composable<AetherDestination.Chat> {
        ChatThemed { ConversationRoute(onNavigate = { navigator.navigate(it) }, onBack = navigator::back) }
    }
    composable<AetherDestination.Thread> {
        ChatThemed { ThreadRoute(onBack = navigator::back, onNavigate = { navigator.navigate(it) }) }
    }
    composable<AetherDestination.Forward> {
        ForwardRoute(onDone = navigator::back, onBack = navigator::back)
    }
    composable<AetherDestination.StarredMessages> {
        StarredRoute(onNavigate = { navigator.navigate(it) }, onBack = navigator::back)
    }
    composable<AetherDestination.ScheduledMessages> {
        ScheduledRoute(onBack = navigator::back)
    }
    composable<AetherDestination.ContactInfo> {
        ContactInfoRoute(
            onNavigate = { navigator.navigate(it) },
            onBack = navigator::back,
            onChatDeleted = { navigator.navigate(AetherDestination.Home, popUpToHome = true) },
        )
    }
    composable<AetherDestination.SharedMedia> {
        SharedMediaRoute(onNavigate = { navigator.navigate(it) }, onBack = navigator::back)
    }
    composable<AetherDestination.SafetyNumber> {
        SafetyNumberRoute(onBack = navigator::back)
    }
    composable<AetherDestination.MediaViewer> {
        MediaViewerRoute(onBack = navigator::back)
    }
}
