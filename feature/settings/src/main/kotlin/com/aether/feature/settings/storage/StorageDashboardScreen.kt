package com.aether.feature.settings.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.autodownload.AutoDownloadCategory
import com.aether.core.media.autodownload.AutoDownloadMatrix
import com.aether.core.media.autodownload.AutoDownloadNetwork
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsNote
import com.aether.feature.settings.ui.SettingsNotice
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import java.util.Locale

@Composable
fun StorageDashboardRoute(onBack: () -> Unit, viewModel: StorageViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StorageDashboardScreen(
        state = state,
        onBack = onBack,
        actions = StorageActions(
            onCleanLargeFiles = viewModel::cleanLargeFiles,
            onClearMediaCache = viewModel::clearMediaCache,
            onClearChat = viewModel::clearChat,
            onPeriod = viewModel::setPeriod,
            onDismissResult = viewModel::dismissResult,
            onAutoDownload = viewModel::setAutoDownload,
        ),
    )
}

@Stable
class StorageActions(
    val onCleanLargeFiles: () -> Unit,
    val onClearMediaCache: () -> Unit,
    val onClearChat: (String) -> Unit,
    val onPeriod: (SavingsPeriod) -> Unit,
    val onDismissResult: () -> Unit,
    val onAutoDownload: (AutoDownloadNetwork, AutoDownloadCategory, Boolean) -> Unit = { _, _, _ -> },
)

/** Which confirmation is open: a [StorageOperation] name, or `chat:<id>` for a single chat. */
private const val CONFIRM_CHAT_PREFIX = "chat:"

@Composable
fun StorageDashboardScreen(state: StorageUiState, onBack: () -> Unit, actions: StorageActions) {
    var confirming by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsScreenScaffold(
        title = stringResource(R.string.settings_storage_title),
        onBack = onBack,
        overlay = {
            confirming?.let { key ->
                StorageConfirmDialog(
                    key = key,
                    state = state,
                    actions = actions,
                    onDismiss = { confirming = null },
                )
            }
        },
    ) {
        item { UsageSection(state) { chatId -> confirming = CONFIRM_CHAT_PREFIX + chatId } }
        item {
            CleanupSection(
                state = state,
                onCleanLarge = { confirming = StorageOperation.CleanLargeFiles.name },
                onClearCache = { confirming = StorageOperation.ClearMediaCache.name },
                onDismissResult = actions.onDismissResult,
            )
        }
        items(AutoDownloadNetwork.entries.reversed(), key = { "auto-download-$it" }) { network ->
            AutoDownloadSection(network, state.autoDownload, actions.onAutoDownload)
        }
        item { SavingsSection(state, actions.onPeriod) }
        item { ChatsSection(state) { chatId -> confirming = CONFIRM_CHAT_PREFIX + chatId } }
    }
}

@Composable
internal fun formatBytes(bytes: Long): String {
    val kb = 1_000.0
    val mb = kb * kb
    val gb = mb * kb
    return when {
        bytes < kb -> "$bytes بایت"
        bytes < mb -> String.format(Locale.ROOT, "%.0f کیلوبایت", bytes / kb)
        bytes < gb -> String.format(Locale.ROOT, "%.1f مگابایت", bytes / mb)
        else -> String.format(Locale.ROOT, "%.2f گیگابایت", bytes / gb)
    }
}

/** How much there is, in large figures, over the raft of chats it is made of. */
@Composable
private fun UsageSection(state: StorageUiState, onPick: (String) -> Unit) {
    val total = formatBytes(state.totalMediaBytes)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = SettingsMargin, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SculptedText(total, size = 44.sp)
        Text(
            pluralStringResource(R.plurals.settings_storage_files, state.totalFiles, state.totalFiles),
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.inkSecondary,
        )
        val names = remember(state.chats) { state.chats.associate { it.chatId to it.title } }
        val others = stringResource(R.string.settings_storage_other_chats)
        val hidden = stringResource(R.string.settings_storage_hidden_chat)
        if (state.slices.isNotEmpty()) {
            StorageRaft(
                slices = state.slices,
                names = { slice -> if (slice.chatId == null) others else names[slice.chatId] ?: hidden },
                description = stringResource(R.string.settings_storage_chart_description, total),
                onPick = { if (state.running == null) onPick(it) },
                modifier = Modifier.padding(vertical = 18.dp).testTag(StorageTestTags.RAFT),
            )
        }
        Text(
            stringResource(R.string.settings_storage_cache_size, formatBytes(state.cacheBytes)),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
        )
    }
}

@Composable
private fun CleanupSection(state: StorageUiState, onCleanLarge: () -> Unit, onClearCache: () -> Unit, onDismissResult: () -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_storage_cleanup),
        footer = stringResource(R.string.settings_storage_cleanup_footer),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = SettingsMargin, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val busy = state.running != null
            SettingsPrimaryButton(
                text = stringResource(
                    if (state.running == StorageOperation.CleanLargeFiles) {
                        R.string.settings_storage_working
                    } else {
                        R.string.settings_storage_clean_large
                    },
                ),
                onClick = onCleanLarge,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag(StorageTestTags.CLEAN_LARGE),
            )
            SettingsSecondaryButton(
                text = stringResource(
                    if (state.running == StorageOperation.ClearMediaCache) {
                        R.string.settings_storage_working
                    } else {
                        R.string.settings_storage_clear_cache
                    },
                ),
                onClick = onClearCache,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag(StorageTestTags.CLEAR_CACHE),
            )
        }
        state.lastResult?.let { result ->
            SettingsNotice(cleanupText(result), onDismissResult, textTag = StorageTestTags.RESULT, failed = !result.succeeded)
        }
    }
}

@Composable
private fun cleanupText(result: CleanupResult): String = if (result.succeeded) {
    pluralStringResource(R.plurals.settings_storage_freed, result.files, formatBytes(result.freedBytes), result.files)
} else {
    stringResource(R.string.settings_storage_failed)
}

@Composable
private fun AutoDownloadSection(
    network: AutoDownloadNetwork,
    matrix: AutoDownloadMatrix,
    onChange: (AutoDownloadNetwork, AutoDownloadCategory, Boolean) -> Unit,
) {
    SettingsSection(title = stringResource(network.labelRes())) {
        AutoDownloadCategory.entries.forEach { category ->
            SettingsSwitchRow(
                title = stringResource(category.labelRes()),
                checked = matrix.isEnabled(network, category),
                onCheckedChange = { onChange(network, category, it) },
                modifier = Modifier.testTag(StorageTestTags.autoDownload(network, category)),
            )
        }
    }
}

private fun AutoDownloadNetwork.labelRes() = when (this) {
    AutoDownloadNetwork.WIFI -> R.string.settings_storage_download_wifi
    AutoDownloadNetwork.CELLULAR -> R.string.settings_storage_download_mobile
    AutoDownloadNetwork.ROAMING_2G -> R.string.settings_storage_download_roaming
}

private fun AutoDownloadCategory.labelRes() = when (this) {
    AutoDownloadCategory.PHOTOS -> R.string.settings_storage_download_photos
    AutoDownloadCategory.VOICE_NOTES -> R.string.settings_storage_download_voice
    AutoDownloadCategory.VIDEOS -> R.string.settings_storage_download_videos
    AutoDownloadCategory.DOCUMENTS -> R.string.settings_storage_download_documents
}

@Composable
private fun SavingsSection(state: StorageUiState, onPeriod: (SavingsPeriod) -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_storage_savings),
        footer = stringResource(R.string.settings_storage_savings_footer, formatBytes(state.totalSavedBytes)),
    ) {
        SavingsPeriod.entries.forEach { period ->
            SettingsRadioRow(
                label = stringResource(period.labelRes()),
                selected = period == state.period,
                onSelect = { onPeriod(period) },
            )
        }
        val maxRaw = state.savings.maxOfOrNull { it.rawBytes } ?: 0L
        state.savings.forEach { savings ->
            SavingsBar(
                savings = savings,
                maxRaw = maxRaw,
                title = stringResource(savings.codec.labelRes()),
                detail = stringResource(
                    R.string.settings_storage_saved_detail,
                    formatBytes(savings.savedBytes),
                    (savings.ratio * PERCENT).toInt(),
                ),
            )
        }
    }
}

@Composable
private fun ChatsSection(state: StorageUiState, onClear: (String) -> Unit) {
    SettingsSection(title = stringResource(R.string.settings_storage_by_chat)) {
        if (state.chats.isEmpty()) {
            SettingsNote(stringResource(R.string.settings_storage_empty))
        }
        state.chats.forEach { chat ->
            val name = chat.title ?: stringResource(R.string.settings_storage_hidden_chat)
            AetherRow(
                title = name,
                subtitle = stringResource(
                    R.string.settings_storage_chat_summary,
                    formatBytes(chat.bytes),
                    pluralStringResource(R.plurals.settings_storage_files, chat.files, chat.files),
                ),
                enabled = state.running == null,
                onClick = { onClear(chat.chatId) },
                leading = {
                    AetherAvatar(AvatarUiModel(id = chat.chatId, displayName = name), size = 46.dp, contentDescription = null)
                },
                trailing = {
                    Icon(AetherIcon.Delete.image, null, Modifier.size(20.dp), tint = AetherTheme.colors.inkSecondary)
                },
                modifier = Modifier.testTag(StorageTestTags.chat(chat.chatId)),
            )
        }
    }
}

@Composable
private fun StorageConfirmDialog(key: String, state: StorageUiState, actions: StorageActions, onDismiss: () -> Unit) {
    val chatId = key.removePrefix(CONFIRM_CHAT_PREFIX).takeIf { key.startsWith(CONFIRM_CHAT_PREFIX) }
    val chat = chatId?.let { id -> state.chats.firstOrNull { it.chatId == id } }
    val (title, body, confirm) = when {
        chatId != null -> Triple(
            stringResource(
                R.string.settings_storage_confirm_chat_title,
                chat?.title ?: stringResource(R.string.settings_storage_hidden_chat),
            ),
            stringResource(R.string.settings_storage_confirm_chat_body, formatBytes(chat?.bytes ?: 0)),
            { actions.onClearChat(chatId) },
        )
        key == StorageOperation.CleanLargeFiles.name -> Triple(
            stringResource(R.string.settings_storage_clean_large),
            stringResource(R.string.settings_storage_confirm_large_body),
            actions.onCleanLargeFiles,
        )
        else -> Triple(
            stringResource(R.string.settings_storage_clear_cache),
            stringResource(R.string.settings_storage_confirm_cache_body),
            actions.onClearMediaCache,
        )
    }
    AetherDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = AetherTheme.typography.title, color = AetherTheme.colors.ink) },
        text = { Text(body, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary) },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_storage_confirm_delete),
                onClick = {
                    confirm()
                    onDismiss()
                },
                modifier = Modifier.testTag(StorageTestTags.CONFIRM),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

private fun SavingsPeriod.labelRes() = when (this) {
    SavingsPeriod.Week -> R.string.settings_storage_period_week
    SavingsPeriod.Month -> R.string.settings_storage_period_month
    SavingsPeriod.Year -> R.string.settings_storage_period_year
}

private fun SavingsCodec.labelRes() = when (this) {
    SavingsCodec.Zstd -> R.string.settings_storage_codec_zstd
    SavingsCodec.ThumbHash -> R.string.settings_storage_codec_thumbhash
    SavingsCodec.Opus -> R.string.settings_storage_codec_opus
}

private const val PERCENT = 100

object StorageTestTags {
    const val RAFT = "storage-raft"
    const val CLEAN_LARGE = "storage-clean-large"
    const val CLEAR_CACHE = "storage-clear-cache"
    const val CONFIRM = "storage-confirm"
    const val RESULT = "storage-result"
    fun chat(chatId: String) = "storage-chat-$chatId"
    fun autoDownload(network: AutoDownloadNetwork, category: AutoDownloadCategory) = "storage-download-$network-$category"
}
