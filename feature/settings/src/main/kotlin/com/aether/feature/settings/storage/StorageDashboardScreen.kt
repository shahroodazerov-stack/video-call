package com.aether.feature.settings.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.autodownload.AutoDownloadCategory
import com.aether.core.media.autodownload.AutoDownloadMatrix
import com.aether.core.media.autodownload.AutoDownloadNetwork
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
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
        item { UsageSection(state) }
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

@Composable
private fun UsageSection(state: StorageUiState) {
    SettingsSection(title = stringResource(R.string.settings_storage_usage)) {
        val total = formatBytes(state.totalMediaBytes)
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StorageDonut(
                slices = state.slices,
                description = stringResource(R.string.settings_storage_chart_description, total),
                modifier = Modifier.testTag(StorageTestTags.DONUT),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(total, style = AetherTheme.typography.display, color = AetherTheme.colors.ink)
                Text(
                    pluralStringResource(R.plurals.settings_storage_files, state.totalFiles, state.totalFiles),
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.inkSecondary,
                )
                val colors = sliceColors()
                val names = state.chats.associate { it.chatId to it.title }
                state.slices.forEachIndexed { index, slice ->
                    val label = when {
                        slice.chatId == null -> stringResource(R.string.settings_storage_other_chats)
                        else -> names[slice.chatId] ?: stringResource(R.string.settings_storage_hidden_chat)
                    }
                    LegendRow(colors.forSlice(index, slice), label, formatBytes(slice.bytes))
                }
            }
        }
        Text(
            stringResource(R.string.settings_storage_cache_size, formatBytes(state.cacheBytes)),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun CleanupSection(state: StorageUiState, onCleanLarge: () -> Unit, onClearCache: () -> Unit, onDismissResult: () -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_storage_cleanup),
        footer = stringResource(R.string.settings_storage_cleanup_footer),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            state.lastResult?.let { result -> CleanupResultLine(result, onDismissResult) }
        }
    }
}

@Composable
private fun CleanupResultLine(result: CleanupResult, onDismiss: () -> Unit) {
    val text = if (result.succeeded) {
        pluralStringResource(R.plurals.settings_storage_freed, result.files, formatBytes(result.freedBytes), result.files)
    } else {
        stringResource(R.string.settings_storage_failed)
    }
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = AetherTheme.typography.bodySmall,
            color = if (result.succeeded) AetherTheme.colors.online else AetherTheme.colors.error,
            modifier = Modifier.weight(1f).testTag(StorageTestTags.RESULT),
        )
        SettingsSecondaryButton(text = stringResource(R.string.settings_action_dismiss), onClick = onDismiss)
    }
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
            Text(
                stringResource(R.string.settings_storage_empty),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(16.dp),
            )
        }
        state.chats.forEach { chat ->
            SettingsNavigationRow(
                title = chat.title ?: stringResource(R.string.settings_storage_hidden_chat),
                summary = stringResource(
                    R.string.settings_storage_chat_summary,
                    formatBytes(chat.bytes),
                    pluralStringResource(R.plurals.settings_storage_files, chat.files, chat.files),
                ),
                icon = Icons.Filled.Delete,
                showChevron = false,
                enabled = state.running == null,
                onClick = { onClear(chat.chatId) },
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
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = AetherTheme.colors.surfaceElevated,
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
    const val DONUT = "storage-donut"
    const val CLEAN_LARGE = "storage-clean-large"
    const val CLEAR_CACHE = "storage-clear-cache"
    const val CONFIRM = "storage-confirm"
    const val RESULT = "storage-result"
    fun chat(chatId: String) = "storage-chat-$chatId"
    fun autoDownload(network: AutoDownloadNetwork, category: AutoDownloadCategory) = "storage-download-$network-$category"
}
