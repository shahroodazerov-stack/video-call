package com.aether.feature.settings.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.settings.accessibility.AccessibilityRoute
import com.aether.feature.settings.accessibility.SettingsEnvironment
import com.aether.feature.settings.appearance.ChatAppearanceRoute
import com.aether.feature.settings.backup.BackupRoute
import com.aether.feature.settings.backup.RestoreBackupRoute
import com.aether.feature.settings.devices.LinkedDevicesRoute
import com.aether.feature.settings.diagnostics.DiagnosticsRoute
import com.aether.feature.settings.language.LanguageRoute
import com.aether.feature.settings.network.NetworkLabRoute
import com.aether.feature.settings.notifications.NotificationStudioRoute
import com.aether.feature.settings.privacy.PrivacyDashboardRoute
import com.aether.feature.settings.report.ReportRoute
import com.aether.feature.settings.root.SettingsRootRoute
import com.aether.feature.settings.security.SecurityCenterRoute
import com.aether.feature.settings.stealth.StealthBridgesRoute
import com.aether.feature.settings.storage.StorageDashboardRoute
import com.aether.feature.settings.theme.ThemeStudioRoute

/**
 * Registers every `:feature:settings` destination. `:app` calls this inside its `NavHost`; cross-feature targets
 * ([AetherDestination.LinkDeviceScanner]) is routed through [navigator] and registered by
 * its owning feature. Each screen runs inside [SettingsEnvironment] so the accessibility preferences (high-contrast
 * outlines, reduced motion, larger touch targets) apply everywhere.
 */
fun NavGraphBuilder.settingsGraph(navigator: AetherNavigator) {
    composable<AetherDestination.Settings> {
        SettingsEnvironment { SettingsRootRoute(onNavigate = { navigator.navigate(it) }, onBack = navigator::back) }
    }
    composable<AetherDestination.PrivacyDashboard> {
        SettingsEnvironment { PrivacyDashboardRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.SecurityCenter> {
        SettingsEnvironment {
            SecurityCenterRoute(onBack = navigator::back, onManageDevices = { navigator.navigate(AetherDestination.LinkedDevices) })
        }
    }
    composable<AetherDestination.ThemeStudio> {
        SettingsEnvironment { ThemeStudioRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.ChatAppearance> {
        SettingsEnvironment { ChatAppearanceRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.Notifications> {
        SettingsEnvironment { NotificationStudioRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.StorageAndData> {
        SettingsEnvironment { StorageDashboardRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.Backup> {
        SettingsEnvironment { BackupRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.RestoreBackup> {
        SettingsEnvironment { RestoreBackupRoute(onDone = { navigator.navigate(AetherDestination.ProfileSetup) }) }
    }
    composable<AetherDestination.Language> {
        SettingsEnvironment { LanguageRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.LinkedDevices> {
        SettingsEnvironment {
            LinkedDevicesRoute(
                onBack = navigator::back,
                onLinkDevice = { navigator.navigate(AetherDestination.LinkDeviceScanner(fromSettings = true)) },
            )
        }
    }
    composable<AetherDestination.Accessibility> {
        SettingsEnvironment { AccessibilityRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.NetworkLab> {
        SettingsEnvironment {
            NetworkLabRoute(
                onBack = navigator::back,
                onOpenStealthBridges = { navigator.navigate(AetherDestination.StealthBridges) },
            )
        }
    }
    composable<AetherDestination.StealthBridges> {
        SettingsEnvironment { StealthBridgesRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.Report> {
        SettingsEnvironment { ReportRoute(onBack = navigator::back) }
    }
    composable<AetherDestination.Diagnostics> {
        SettingsEnvironment { DiagnosticsRoute(onBack = navigator::back) }
    }
}
