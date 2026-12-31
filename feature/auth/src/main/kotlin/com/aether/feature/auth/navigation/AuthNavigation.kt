package com.aether.feature.auth.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.auth.contacts.AddContactRoute
import com.aether.feature.auth.link.LinkDeviceRoute
import com.aether.feature.auth.number.ChangeNumberRoute
import com.aether.feature.auth.onboarding.OnboardingScreen
import com.aether.feature.auth.phone.AuthExit
import com.aether.feature.auth.phone.PhoneAuthRoute
import com.aether.feature.auth.profile.ProfileSetupRoute
import com.aether.feature.auth.server.ServerConnectRoute

/**
 * Registers every `:feature:auth` destination inside `:app`'s NavHost. Cross-feature targets (Home after sign-up)
 * go through [navigator] as typed [AetherDestination]s.
 */
fun NavGraphBuilder.authGraph(navigator: AetherNavigator) {
    composable<AetherDestination.Onboarding> {
        OnboardingScreen(
            onGetStarted = { navigator.navigate(AetherDestination.PhoneAuth) },
            onOwnServer = { navigator.navigate(AetherDestination.ServerConnect()) },
            onLinkDevice = { navigator.navigate(AetherDestination.LinkDeviceScanner(fromSettings = false)) },
        )
    }
    composable<AetherDestination.ServerConnect> {
        ServerConnectRoute(onBack = navigator::back)
    }
    composable<AetherDestination.PhoneAuth> {
        PhoneAuthRoute(
            onExit = { exit ->
                when (exit) {
                    AuthExit.ProfileSetup -> navigator.navigate(AetherDestination.RestoreBackup)
                    AuthExit.Home -> navigator.navigate(AetherDestination.Home, popUpToHome = true)
                }
            },
            onOpenStealthBridges = { navigator.navigate(AetherDestination.StealthBridges) },
        )
    }
    composable<AetherDestination.ChangeNumber> {
        ChangeNumberRoute(onBack = navigator::back)
    }
    composable<AetherDestination.AddContact> {
        AddContactRoute(onOpenContact = { navigator.navigate(AetherDestination.ContactInfo(it)) }, onBack = navigator::back)
    }
    composable<AetherDestination.LinkDeviceScanner> { entry ->
        val fromSettings = entry.toRoute<AetherDestination.LinkDeviceScanner>().fromSettings
        LinkDeviceRoute(
            onBack = navigator::back,
            onFinished = { if (fromSettings) navigator.back() else navigator.navigate(AetherDestination.Home, popUpToHome = true) },
        )
    }
    composable<AetherDestination.ProfileSetup> {
        ProfileSetupRoute(onDone = { navigator.navigate(AetherDestination.Home, popUpToHome = true) })
    }
    composable<AetherDestination.EditProfile> {
        ProfileSetupRoute(onDone = navigator::back, onBack = navigator::back)
    }
}
