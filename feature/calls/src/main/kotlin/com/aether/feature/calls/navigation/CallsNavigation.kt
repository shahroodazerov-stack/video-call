package com.aether.feature.calls.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.calls.history.CallHistoryRoute
import com.aether.feature.calls.link.JoinCallLinkRoute
import com.aether.feature.calls.link.NewCallLinkRoute
import com.aether.feature.calls.ptt.PushToTalkRoute
import com.aether.feature.calls.start.OngoingCallRoute
import com.aether.feature.calls.start.StartCallRoute

/**
 * Registers every `:feature:calls` destination. `:app` calls this inside its `NavHost`; call notifications reach
 * [AetherDestination.ActiveCall] through `MainActivity`'s intent mapping, chats reach [AetherDestination.StartCall] and
 * [AetherDestination.PushToTalk] through the navigator.
 */
fun NavGraphBuilder.callsGraph(navigator: AetherNavigator) {
    composable<AetherDestination.CallHistory> {
        CallHistoryRoute(
            onOpenCall = { navigator.navigate(AetherDestination.ActiveCall(it)) },
            onNewLink = { navigator.navigate(AetherDestination.NewCallLink) },
            onBack = navigator::back,
        )
    }
    composable<AetherDestination.ActiveCall> { entry ->
        val route = entry.toRoute<AetherDestination.ActiveCall>()
        OngoingCallRoute(onFinished = navigator::back, answerCallId = route.callId.takeIf { route.answer })
    }
    composable<AetherDestination.StartCall> { entry ->
        val route = entry.toRoute<AetherDestination.StartCall>()
        StartCallRoute(chatId = route.chatId, video = route.video, onFinished = navigator::back)
    }
    composable<AetherDestination.NewCallLink> {
        NewCallLinkRoute(
            onOpen = { navigator.navigate(AetherDestination.JoinCallLink(it.token, it.key)) },
            onBack = navigator::back,
        )
    }
    composable<AetherDestination.JoinCallLink> { entry ->
        val route = entry.toRoute<AetherDestination.JoinCallLink>()
        JoinCallLinkRoute(token = route.token, key = route.key, onBack = navigator::back)
    }
    composable<AetherDestination.PushToTalk> { entry ->
        val route = entry.toRoute<AetherDestination.PushToTalk>()
        PushToTalkRoute(chatId = route.chatId, onBack = navigator::back)
    }
}
