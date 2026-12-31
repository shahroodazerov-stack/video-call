package com.aether.feature.settings.notifications

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.database.prefs.LockScreenPrivacy
import com.aether.core.database.prefs.VibrationPattern
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

@Composable
fun NotificationStudioRoute(onBack: () -> Unit, viewModel: NotificationStudioViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var toneTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(PickNotificationTone()) { pick ->
        val target = toneTarget
        toneTarget = null
        if (pick.cancelled || target == null) return@rememberLauncherForActivityResult
        when (target) {
            ToneTarget.MESSAGES -> viewModel.setMessageTone(pick.stored)
            ToneTarget.GROUPS -> viewModel.setGroupTone(pick.stored)
            else -> ToneTarget.chatIdOf(target)?.let { viewModel.setChatTone(it, pick.stored) }
        }
    }
    val pickerTitle = stringResource(R.string.settings_notifications_pick_tone)
    val context = LocalContext.current
    NotificationStudioScreen(
        state = state,
        onBack = onBack,
        actions = NotificationStudioActions(
            onLockScreenPrivacy = viewModel::setLockScreenPrivacy,
            onPickTone = { target, current ->
                toneTarget = target
                runCatching { picker.launch(ToneRequest(current, pickerTitle)) }
                    .onFailure { if (it !is ActivityNotFoundException) throw it }
            },
            onPreviewVibration = viewModel.vibrationPreviewer::play,
            onMessageVibration = viewModel::setMessageVibration,
            onGroupVibration = viewModel::setGroupVibration,
            onInAppSounds = viewModel::setInAppSounds,
            onCustomizeChat = viewModel::customizeChat,
            onChatVibration = viewModel::setChatVibration,
            onChatHighPriority = viewModel::setChatHighPriority,
            onRemoveChat = viewModel::removeChat,
            onOpenChannelSettings = { channelId -> context.startSystemSettings(channelId) },
            onOpenSystemSettings = { context.startSystemSettings(null) },
        ),
    )
}

private fun Context.startSystemSettings(channelId: String?) {
    val intent = if (channelId != null) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }
    startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Callbacks of the notification studio, grouped so the composable stays skippable. */
@Stable
class NotificationStudioActions(
    val onLockScreenPrivacy: (LockScreenPrivacy) -> Unit,
    /** Launches the system tone picker for a [ToneTarget] with the currently stored tone. */
    val onPickTone: (target: String, current: String?) -> Unit,
    val onPreviewVibration: (VibrationPattern) -> Unit,
    val onMessageVibration: (VibrationPattern) -> Unit,
    val onGroupVibration: (VibrationPattern) -> Unit,
    val onInAppSounds: (Boolean) -> Unit,
    val onCustomizeChat: (String) -> Unit,
    val onChatVibration: (String, VibrationPattern?) -> Unit,
    val onChatHighPriority: (String, Boolean) -> Unit,
    val onRemoveChat: (String) -> Unit,
    val onOpenChannelSettings: (String) -> Unit,
    val onOpenSystemSettings: () -> Unit,
)

@Composable
fun NotificationStudioScreen(state: NotificationStudioUiState, onBack: () -> Unit, actions: NotificationStudioActions) {
    var vibrationTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var openChat by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingChat by rememberSaveable { mutableStateOf(false) }
    SettingsScreenScaffold(
        title = stringResource(R.string.settings_notifications_title),
        onBack = onBack,
        overlay = {
            NotificationDialogs(
                state = state,
                actions = actions,
                vibrationTarget = vibrationTarget,
                onVibrationTarget = { vibrationTarget = it },
                openChat = openChat,
                onOpenChat = { openChat = it },
                pickingChat = pickingChat,
                onPickingChat = { pickingChat = it },
            )
        },
    ) {
        item { LockScreenSection(state.lockScreenPrivacy, actions.onLockScreenPrivacy) }
        item {
            DefaultsSection(
                title = stringResource(R.string.settings_notifications_messages),
                tone = state.messageTone,
                vibration = state.messageVibration,
                onTone = { actions.onPickTone(ToneTarget.MESSAGES, state.messageTone.uri) },
                onVibration = { vibrationTarget = ToneTarget.MESSAGES },
            )
        }
        item {
            DefaultsSection(
                title = stringResource(R.string.settings_notifications_groups),
                tone = state.groupTone,
                vibration = state.groupVibration,
                onTone = { actions.onPickTone(ToneTarget.GROUPS, state.groupTone.uri) },
                onVibration = { vibrationTarget = ToneTarget.GROUPS },
            )
        }
        item {
            CustomChatsSection(
                chats = state.customChats,
                canAdd = state.chatOptions.isNotEmpty(),
                onOpen = { openChat = it },
                onAdd = { pickingChat = true },
                onRemove = actions.onRemoveChat,
            )
        }
        item {
            SettingsSection(title = stringResource(R.string.settings_notifications_section_general)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_notifications_in_app_sounds),
                    summary = stringResource(R.string.settings_notifications_in_app_sounds_summary),
                    checked = state.inAppSounds,
                    onCheckedChange = actions.onInAppSounds,
                )
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_notifications_system),
                    summary = stringResource(R.string.settings_notifications_system_summary),
                    icon = AetherIcon.Settings.image,
                    onClick = actions.onOpenSystemSettings,
                )
            }
        }
    }
}

@Composable
private fun NotificationDialogs(
    state: NotificationStudioUiState,
    actions: NotificationStudioActions,
    vibrationTarget: String?,
    onVibrationTarget: (String?) -> Unit,
    openChat: String?,
    onOpenChat: (String?) -> Unit,
    pickingChat: Boolean,
    onPickingChat: (Boolean) -> Unit,
) {
    if (vibrationTarget != null) {
        val chatId = ToneTarget.chatIdOf(vibrationTarget)
        val initial = when {
            vibrationTarget == ToneTarget.MESSAGES -> state.messageVibration
            vibrationTarget == ToneTarget.GROUPS -> state.groupVibration
            else -> state.customChats.firstOrNull { it.chatId == chatId }?.vibration ?: state.messageVibration
        }
        VibrationPatternDialog(
            initial = initial,
            onPreview = actions.onPreviewVibration,
            onSave = { pattern ->
                when {
                    vibrationTarget == ToneTarget.MESSAGES -> actions.onMessageVibration(pattern)
                    vibrationTarget == ToneTarget.GROUPS -> actions.onGroupVibration(pattern)
                    chatId != null -> actions.onChatVibration(chatId, pattern)
                }
                onVibrationTarget(null)
            },
            onDismiss = { onVibrationTarget(null) },
        )
        return
    }
    val chat = state.customChats.firstOrNull { it.chatId == openChat }
    if (chat != null) {
        ChatNotificationDialog(
            chat = chat,
            defaultVibration = state.messageVibration,
            actions = actions,
            onEditVibration = { onVibrationTarget(ToneTarget.chat(chat.chatId)) },
            onDismiss = { onOpenChat(null) },
        )
    } else if (pickingChat) {
        ChatPickerDialog(
            options = state.chatOptions,
            onPick = { chatId ->
                actions.onCustomizeChat(chatId)
                onPickingChat(false)
                onOpenChat(chatId)
            },
            onDismiss = { onPickingChat(false) },
        )
    }
}

@Composable
private fun LockScreenSection(selected: LockScreenPrivacy, onSelect: (LockScreenPrivacy) -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_notifications_lock_screen),
        footer = stringResource(R.string.settings_notifications_lock_screen_footer),
    ) {
        LockScreenPrivacy.entries.forEach { mode ->
            SettingsRadioRow(
                label = stringResource(mode.labelRes()),
                summary = stringResource(mode.summaryRes()),
                selected = mode == selected,
                onSelect = { onSelect(mode) },
                modifier = Modifier.testTag(NotificationTestTags.lockScreen(mode)),
            )
        }
    }
}

@Composable
private fun DefaultsSection(title: String, tone: ToneUi, vibration: VibrationPattern, onTone: () -> Unit, onVibration: () -> Unit) {
    SettingsSection(title = title) {
        SettingsNavigationRow(
            title = stringResource(R.string.settings_notifications_tone),
            summary = toneLabel(tone),
            icon = AetherIcon.Bell.image,
            onClick = onTone,
        )
        SettingsNavigationRow(
            title = stringResource(R.string.settings_notifications_vibration),
            summary = vibrationSummary(vibration),
            icon = AetherIcon.Wave.image,
            onClick = onVibration,
        )
    }
}

@Composable
private fun CustomChatsSection(
    chats: ImmutableList<CustomChatUi>,
    canAdd: Boolean,
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
) {
    val removeLabel = stringResource(R.string.settings_notifications_remove_custom)
    SettingsSection(
        title = stringResource(R.string.settings_notifications_custom_chats),
        footer = stringResource(R.string.settings_notifications_custom_chats_footer),
    ) {
        chats.forEach { chat ->
            SettingsNavigationRow(
                title = chat.title ?: stringResource(R.string.settings_channel_unnamed_chat),
                summary = stringResource(
                    R.string.settings_notifications_chat_summary,
                    toneLabel(chat.tone, inherited = true),
                    chat.vibration?.let { vibrationSummary(it) } ?: stringResource(R.string.settings_notifications_inherit),
                ),
                icon = AetherIcon.Person.image,
                onClick = { onOpen(chat.chatId) },
                modifier = Modifier.testTag(NotificationTestTags.chat(chat.chatId)),
                customActions = persistentListOf(
                    CustomAccessibilityAction(removeLabel) {
                        onRemove(chat.chatId)
                        true
                    },
                ),
            )
        }
        SettingsNavigationRow(
            title = stringResource(R.string.settings_notifications_add_chat),
            icon = AetherIcon.Add.image,
            showChevron = false,
            enabled = canAdd,
            onClick = onAdd,
            modifier = Modifier.testTag(NotificationTestTags.ADD_CHAT),
        )
    }
}

@Composable
private fun ChatNotificationDialog(
    chat: CustomChatUi,
    defaultVibration: VibrationPattern,
    actions: NotificationStudioActions,
    onEditVibration: () -> Unit,
    onDismiss: () -> Unit,
) {
    AetherDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                chat.title ?: stringResource(R.string.settings_channel_unnamed_chat),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_notifications_tone),
                    summary = toneLabel(chat.tone, inherited = true),
                    icon = AetherIcon.Bell.image,
                    onClick = { actions.onPickTone(ToneTarget.chat(chat.chatId), chat.tone.uri) },
                )
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_notifications_vibration),
                    summary = vibrationSummary(chat.vibration ?: defaultVibration),
                    icon = AetherIcon.Wave.image,
                    onClick = onEditVibration,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_notifications_high_priority),
                    summary = stringResource(R.string.settings_notifications_high_priority_summary),
                    checked = chat.highPriority,
                    onCheckedChange = { actions.onChatHighPriority(chat.chatId, it) },
                )
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_notifications_channel_settings),
                    icon = AetherIcon.Settings.image,
                    onClick = { actions.onOpenChannelSettings(chat.channelId) },
                )
            }
        },
        confirmButton = { SettingsPrimaryButton(text = stringResource(R.string.settings_action_close), onClick = onDismiss) },
        dismissButton = {
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_notifications_remove_custom),
                onClick = {
                    actions.onRemoveChat(chat.chatId)
                    onDismiss()
                },
                modifier = Modifier.testTag(NotificationTestTags.REMOVE_CHAT),
            )
        },
    )
}

@Composable
private fun ChatPickerDialog(options: ImmutableList<ChatOption>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AetherDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.settings_notifications_pick_chat),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { option ->
                    SettingsNavigationRow(
                        title = option.title ?: stringResource(R.string.settings_channel_unnamed_chat),
                        icon = AetherIcon.Person.image,
                        showChevron = false,
                        onClick = { onPick(option.chatId) },
                        modifier = Modifier.testTag(NotificationTestTags.pickChat(option.chatId)),
                    )
                }
            }
        },
        confirmButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

@Composable
private fun toneLabel(tone: ToneUi, inherited: Boolean = false): String = when {
    tone.isSilent -> stringResource(R.string.settings_notifications_tone_silent)
    tone.isDefault && inherited -> stringResource(R.string.settings_notifications_inherit)
    tone.isDefault -> stringResource(R.string.settings_notifications_tone_default)
    else -> tone.title ?: stringResource(R.string.settings_notifications_tone_custom)
}

private fun LockScreenPrivacy.labelRes() = when (this) {
    LockScreenPrivacy.ShowNameAndMessage -> R.string.settings_lock_show_all
    LockScreenPrivacy.ShowNameOnly -> R.string.settings_lock_name_only
    LockScreenPrivacy.HideAllContent -> R.string.settings_lock_hide_all
}

private fun LockScreenPrivacy.summaryRes() = when (this) {
    LockScreenPrivacy.ShowNameAndMessage -> R.string.settings_lock_show_all_summary
    LockScreenPrivacy.ShowNameOnly -> R.string.settings_lock_name_only_summary
    LockScreenPrivacy.HideAllContent -> R.string.settings_lock_hide_all_summary
}

object NotificationTestTags {
    const val ADD_CHAT = "notifications-add-chat"
    const val REMOVE_CHAT = "notifications-remove-chat"
    fun lockScreen(mode: LockScreenPrivacy) = "notifications-lock-${mode.name}"
    fun chat(chatId: String) = "notifications-chat-$chatId"
    fun pickChat(chatId: String) = "notifications-pick-$chatId"
}
