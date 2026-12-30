package com.aether.feature.settings.testing

import androidx.compose.runtime.Composable
import com.aether.core.crypto.keystore.KeySecurityLevel
import com.aether.core.crypto.transparency.AuditEventType
import com.aether.core.database.model.DevicePlatform
import com.aether.core.database.prefs.AccessibilityPreferences
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.BackupMethod
import com.aether.core.database.prefs.BackupRunStatus
import com.aether.core.database.prefs.BackupVerificationStatus
import com.aether.core.database.prefs.LockScreenPrivacy
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.database.prefs.VibrationPattern
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.network.report.ReportReason
import com.aether.feature.settings.accessibility.AccessibilityActions
import com.aether.feature.settings.accessibility.AccessibilityScreen
import com.aether.feature.settings.accessibility.AccessibilityUiState
import com.aether.feature.settings.appearance.ChatAppearanceScreen
import com.aether.feature.settings.appearance.ChatAppearanceUiState
import com.aether.feature.settings.backup.BackupActions
import com.aether.feature.settings.backup.BackupScreen
import com.aether.feature.settings.backup.BackupUiState
import com.aether.feature.settings.backup.RecoverySetupActions
import com.aether.feature.settings.devices.LinkedDevicesSamples
import com.aether.feature.settings.devices.LinkedDevicesScreen
import com.aether.feature.settings.language.LanguageScreen
import com.aether.feature.settings.language.LanguageUiState
import com.aether.feature.settings.notifications.CustomChatUi
import com.aether.feature.settings.notifications.NotificationStudioActions
import com.aether.feature.settings.notifications.NotificationStudioScreen
import com.aether.feature.settings.notifications.NotificationStudioUiState
import com.aether.feature.settings.notifications.ToneUi
import com.aether.feature.settings.privacy.AudienceRowUi
import com.aether.feature.settings.privacy.ContactOption
import com.aether.feature.settings.privacy.PrivacyActions
import com.aether.feature.settings.privacy.PrivacyDashboardScreen
import com.aether.feature.settings.privacy.PrivacyUiState
import com.aether.feature.settings.report.ReportActions
import com.aether.feature.settings.report.ReportMessageUi
import com.aether.feature.settings.report.ReportScreen
import com.aether.feature.settings.report.ReportUiState
import com.aether.feature.settings.root.SettingsProfileUi
import com.aether.feature.settings.root.SettingsRootScreen
import com.aether.feature.settings.root.SettingsRootUiState
import com.aether.feature.settings.security.AuditEntryUi
import com.aether.feature.settings.security.AuditIntegrity
import com.aether.feature.settings.security.PasskeyUi
import com.aether.feature.settings.security.SecurityActions
import com.aether.feature.settings.security.SecurityCenterScreen
import com.aether.feature.settings.security.SecurityUiState
import com.aether.feature.settings.security.SessionUi
import com.aether.feature.settings.security.TwoStepPinStatus
import com.aether.feature.settings.storage.ChatStorageUi
import com.aether.feature.settings.storage.SavingsCodec
import com.aether.feature.settings.storage.SavingsUi
import com.aether.feature.settings.storage.StorageActions
import com.aether.feature.settings.storage.StorageDashboardScreen
import com.aether.feature.settings.storage.StorageMath
import com.aether.feature.settings.storage.StorageUiState
import com.aether.feature.settings.theme.ThemeStudioActions
import com.aether.feature.settings.theme.ThemeStudioScreen
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList

private const val NOW = 1_765_000_000_000L
private const val HOUR = 3_600_000L

/** Test-only fixtures: every settings screen rendered with representative, deterministic state and no-op actions. */
enum class SettingsScreenSample {
    Root,
    Privacy,
    Security,
    ThemeStudio,
    ChatAppearance,
    Notifications,
    Storage,
    Backup,
    Language,
    Accessibility,
    LinkedDevices,
    Report,
}

@Composable
fun SettingsScreenSample.Render() {
    when (this) {
        SettingsScreenSample.Root -> SettingsRootScreen(
            state = SettingsRootUiState(SettingsProfileUi("u1", "سارا رضایی", "طراحی آرام و خوانا", "سارا")),
            onNavigate = {},
            onBack = {},
        )
        SettingsScreenSample.Privacy -> PrivacyDashboardScreen(state = privacyState(), onBack = {}, actions = privacyActions())
        SettingsScreenSample.Security -> SecurityCenterScreen(state = securityState(), onBack = {}, actions = securityActions())
        SettingsScreenSample.ThemeStudio -> ThemeStudioScreen(preferences = ThemePreferences(), onBack = {}, actions = themeActions())
        SettingsScreenSample.ChatAppearance -> ChatAppearanceScreen(
            state = ChatAppearanceUiState(chatId = "01HZZZZZZZZZZZZZZZZZZZZZZZ", chatTitle = "گروه همکاران"),
            onBack = {},
            onPalette = {},
            onGradient = {},
            onWallpaper = {},
            onReset = {},
        )
        SettingsScreenSample.Notifications -> NotificationStudioScreen(
            state = notificationState(),
            onBack = {},
            actions = notificationActions(),
        )
        SettingsScreenSample.Storage -> StorageDashboardScreen(state = storageState(), onBack = {}, actions = storageActions())
        SettingsScreenSample.Backup -> BackupScreen(state = backupState(), onBack = {}, actions = backupActions())
        SettingsScreenSample.Language -> LanguageScreen(state = LanguageUiState(selected = null, loaded = true), onBack = {}, onSelect = {})
        SettingsScreenSample.LinkedDevices ->
            LinkedDevicesScreen(LinkedDevicesSamples.primary, onBack = {}, onLinkDevice = {}, onLogOut = {})
        SettingsScreenSample.Report -> ReportScreen(
            state = ReportUiState(
                name = "کاربر ناشناس",
                reason = ReportReason.Scam,
                messages = persistentListOf(ReportMessageUi("1", "برنده شدید! شماره حساب خود را بفرستید."), ReportMessageUi("2", null)),
            ),
            actions = ReportActions({}, {}, {}, {}, {}),
            onBack = {},
        )
        SettingsScreenSample.Accessibility -> AccessibilityScreen(
            state = AccessibilityUiState(AccessibilityPreferences(highContrastOutlines = true), systemReducedMotion = true),
            onBack = {},
            actions = AccessibilityActions({}, {}, {}, {}),
        )
    }
}

private fun privacyState() = PrivacyUiState(
    audiences = PrivacySetting.entries.map { setting ->
        val rule = if (setting == PrivacySetting.LastSeen) AudienceRule.MyContactsExcept else AudienceRule.MyContacts
        AudienceRowUi(setting, rule, if (rule == AudienceRule.MyContactsExcept) persistentSetOf("c1") else persistentSetOf())
    }.toImmutableList(),
    contacts = persistentListOf(ContactOption("c1", "آرش کریمی", "آرش"), ContactOption("c2", "مریم نوری", null)),
    contactNames = persistentMapOf("c1" to "آرش کریمی", "c2" to "مریم نوری"),
    protectIpAddressInCalls = true,
    loading = false,
)

private fun privacyActions() = PrivacyActions({ _, _ -> }, { _, _ -> }, {}, {}, {})

private fun securityState() = SecurityUiState(
    keystoreLevel = KeySecurityLevel.STRONGBOX,
    passkeys = persistentListOf(PasskeyUi("pk1", "گوشی همراه اصلی", NOW - 48 * HOUR, NOW - HOUR)),
    pin = TwoStepPinStatus(enabled = true, lastVerifiedAtMillis = NOW - 24 * HOUR),
    sessions = persistentListOf(
        SessionUi(1, "گوشی همراه اصلی", DevicePlatform.ANDROID, isCurrent = true, lastActiveAtMillis = NOW, locationHint = null),
        SessionUi(2, "رایانه رومیزی", DevicePlatform.DESKTOP, isCurrent = false, lastActiveAtMillis = NOW - 5 * HOUR, locationHint = null),
    ),
    auditEntries = persistentListOf(
        AuditEntryUi(2, AuditEventType.DEVICE_LINKED, NOW - 5 * HOUR),
        AuditEntryUi(1, AuditEventType.IDENTITY_KEY_CHANGED, NOW - 30 * HOUR),
    ),
    auditIntegrity = AuditIntegrity.Intact(2),
)

private fun securityActions() = SecurityActions({}, {}, {}, { _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {})

private fun themeActions() = ThemeStudioActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})

private fun notificationState() = NotificationStudioUiState(
    lockScreenPrivacy = LockScreenPrivacy.ShowNameOnly,
    messageTone = ToneUi("content://media/internal/audio/media/12", "بلور"),
    groupVibration = VibrationPattern.HEARTBEAT,
    customChats = persistentListOf(
        CustomChatUi(
            "chat1",
            "گروه همکاران",
            ToneUi(null, null),
            VibrationPattern.SHORT,
            highPriority = true,
            channelId = "aether.chat.chat1.v1",
        ),
    ),
)

private fun notificationActions() = NotificationStudioActions({}, { _, _ -> }, {}, {}, {}, {}, {}, { _, _ -> }, { _, _ -> }, {}, {}, {})

private fun storageState(): StorageUiState {
    val chats = persistentListOf(
        ChatStorageUi("a", "گروه همکاران", 412_000_000, 380),
        ChatStorageUi("b", "آرش کریمی", 96_000_000, 120),
        ChatStorageUi("c", null, 12_000_000, 14),
    )
    return StorageUiState(
        loading = false,
        totalMediaBytes = chats.sumOf { it.bytes },
        totalFiles = chats.sumOf { it.files },
        cacheBytes = 38_000_000,
        chats = chats,
        slices = StorageMath.slices(chats),
        savings = persistentListOf(
            SavingsUi(SavingsCodec.Zstd, 90_000_000, 31_000_000),
            SavingsUi(SavingsCodec.ThumbHash, 420_000_000, 12_000_000),
            SavingsUi(SavingsCodec.Opus, 260_000_000, 58_000_000),
        ),
    )
}

private fun storageActions() = StorageActions({}, {}, {}, {}, {})

private fun backupState() = BackupUiState(
    loaded = true,
    method = BackupMethod.RecoveryKey,
    lastBackupAtMillis = NOW - 3 * HOUR,
    lastUploadedBytes = 4_200_000,
    lastReusedChunks = 812,
    lastRunStatus = BackupRunStatus.Succeeded,
    lastVerifiedAtMillis = NOW - 20 * HOUR,
    lastVerification = BackupVerificationStatus.Healthy,
)

private fun backupActions() = BackupActions(
    onCreateRecoveryKey = {},
    onUsePasskey = {},
    setup = RecoverySetupActions({}, {}, {}, {}, {}, {}),
    onBackUpNow = {},
    onVerify = {},
    onCheckKey = {},
    onWifiOnly = {},
    onRequireCharging = {},
    onFrequency = {},
    onDisable = {},
    onDismissMessage = {},
)
