package com.aether.app.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.navigation.authGraph
import com.aether.feature.calls.navigation.callsGraph
import com.aether.feature.calls.start.OngoingCallHost
import com.aether.feature.chat.navigation.chatGraph
import com.aether.feature.groups.navigation.groupsGraph
import com.aether.feature.home.navigation.homeGraph
import com.aether.feature.settings.navigation.settingsGraph
import com.aether.feature.stories.navigation.storiesGraph
import kotlinx.coroutines.flow.first

/**
 * Root navigation graph: every feature registers its destinations through its `*Graph(navigator)` extension.
 * [start] is decided by the caller from the account state (onboarding before registration, Home after). [deepLink]
 * (notification, call, share or app-link target) is pushed on top of [start] so Back returns into the app.
 */
@Composable
fun AetherNavHost(
    start: AetherDestination,
    deepLink: DeepLinkRequest?,
    modifier: Modifier = Modifier,
    /** The link is consumed: the graph may leave and re-enter composition (app lock) and must not open it twice. */
    onDeepLinkOpened: () -> Unit = {},
    /** Drawn with the graph; told whether the chat list is the current screen. */
    overlay: @Composable (onHome: Boolean) -> Unit = {},
) {
    val controller = rememberNavController()
    val navigator = remember(controller) { AppNavigator(controller) }
    val current by controller.currentBackStackEntryAsState()
    Box(modifier) {
        Column {
            var barShown by remember { mutableStateOf(false) }
            // The call history draws the bar itself.
            val bar = current?.destination?.hasRoute<AetherDestination.CallHistory>() != true
            Box(Modifier.onSizeChanged { barShown = it.height > 0 }) {
                if (bar) OngoingCallHost(onOpenCall = { navigator.navigate(AetherDestination.ActiveCall(it)) })
            }
            // Below the bar the status bar is already accounted for.
            Box(if (barShown) Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars) else Modifier.weight(1f)) {
                AetherGraphs(controller, navigator, start)
            }
        }
        FloatingPlayerHost(navigator)
        overlay(current?.destination?.hasRoute<AetherDestination.Home>() == true)
    }
    LaunchedEffect(deepLink) {
        if (deepLink == null) return@LaunchedEffect
        // Until sign-up reaches the chat list there is nothing to open the target on.
        controller.currentBackStackEntryFlow.first { controller.hasHome() }
        navigator.navigate(deepLink.destination)
        onDeepLinkOpened()
    }
}

@Composable
private fun AetherGraphs(controller: NavHostController, navigator: AetherNavigator, start: AetherDestination) {
    val motion = AetherTheme.motion
    val reducedMotion = motion.reducedMotion
    NavHost(
        navController = controller,
        startDestination = start,
        enterTransition = {
            if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(ENTER_FADE_MS)) + scaleIn(initialScale = ENTER_INITIAL_SCALE, animationSpec = motion.spatialDepth())
            }
        },
        exitTransition = {
            if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(EXIT_FADE_MS)) + scaleOut(targetScale = EXIT_TARGET_SCALE, animationSpec = motion.spatialDepth())
            }
        },
        popEnterTransition = {
            if (reducedMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(POP_ENTER_FADE_MS)) + scaleIn(initialScale = POP_ENTER_INITIAL_SCALE, animationSpec = motion.spatialDepth())
            }
        },
        popExitTransition = {
            if (reducedMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(POP_EXIT_FADE_MS)) + scaleOut(targetScale = POP_EXIT_TARGET_SCALE, animationSpec = motion.spatialDepth())
            }
        },
    ) {
        authGraph(navigator)
        homeGraph(navigator)
        chatGraph(navigator)
        callsGraph(navigator)
        groupsGraph(navigator)
        storiesGraph(navigator)
        settingsGraph(navigator)
        platformGraph(navigator)
    }
}

private fun NavHostController.hasHome(): Boolean = try {
    getBackStackEntry(AetherDestination.Home)
    true
} catch (_: IllegalArgumentException) {
    false
}

/** A one-shot navigation request from an Intent; [id] makes repeated taps on the same target distinct. */
class DeepLinkRequest(val destination: AetherDestination, val id: Long)

private const val ENTER_FADE_MS = 220
private const val EXIT_FADE_MS = 180
private const val POP_ENTER_FADE_MS = 200
private const val POP_EXIT_FADE_MS = 180
private const val ENTER_INITIAL_SCALE = 0.94f
private const val EXIT_TARGET_SCALE = 0.97f
private const val POP_ENTER_INITIAL_SCALE = 0.97f
private const val POP_EXIT_TARGET_SCALE = 0.93f
