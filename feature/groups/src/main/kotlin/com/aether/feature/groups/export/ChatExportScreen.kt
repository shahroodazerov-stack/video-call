package com.aether.feature.groups.export

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.export.ChatExporter
import com.aether.core.sync.export.ExportFormat
import com.aether.core.sync.export.ExportOptions
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.text.NumberFormat
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Outcome of the last export, shown under the button. */
@Immutable
sealed interface ExportOutcome {
    data class Done(val messages: Int, val mediaFiles: Int, val skippedMedia: Int) : ExportOutcome
    data object Failed : ExportOutcome
}

@Immutable
data class ChatExportUiState(
    val format: ExportFormat = ExportFormat.ZIP,
    val includeMedia: Boolean = true,
    val working: Boolean = false,
    val outcome: ExportOutcome? = null,
)

interface ChatExportActions {
    fun onFormat(format: ExportFormat)
    fun onIncludeMedia(enabled: Boolean)

    /** The user tapped "Export…": the screen asks the system for a destination document next. */
    fun onExport()
}

/** A request for the system "create document" picker. */
@Immutable
data class DocumentRequest(val mimeType: String, val suggestedName: String)

@HiltViewModel
class ChatExportViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val exporter: ChatExporter,
) : ViewModel(), ChatExportActions {
    private val chatId: Ulid? = Ulid.parseOrNull(savedState.toRoute<AetherDestination.ChatExport>().chatId)
    private val local = MutableStateFlow(ChatExportUiState())
    private val requests = Channel<DocumentRequest>(Channel.BUFFERED)

    val state: StateFlow<ChatExportUiState> = local.asStateFlow()
    val documentRequests: Flow<DocumentRequest> = requests.receiveAsFlow()

    override fun onFormat(format: ExportFormat) = local.update { it.copy(format = format, outcome = null) }

    override fun onIncludeMedia(enabled: Boolean) = local.update { it.copy(includeMedia = enabled, outcome = null) }

    override fun onExport() {
        val chat = chatId ?: return
        viewModelScope.launch {
            val format = local.value.format
            requests.send(DocumentRequest(format.mimeType, exporter.suggestedName(chat, format)))
        }
    }

    /** The picker returned: null when the user backed out. */
    fun onDocument(uri: Uri?) {
        val chat = chatId ?: return
        uri ?: return
        if (local.value.working) return
        val ui = local.value
        local.update { it.copy(working = true, outcome = null) }
        viewModelScope.launch {
            val outcome = try {
                val options = ExportOptions(ui.format, includeMedia = ui.format == ExportFormat.ZIP && ui.includeMedia)
                exporter.exportTo(uri, chat, options).let { ExportOutcome.Done(it.messages, it.mediaFiles, it.skippedMedia) }
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "chat export failed" }
                ExportOutcome.Failed
            } catch (e: IllegalStateException) {
                SafeLogger.w(TAG, e) { "chat export target not writable" }
                ExportOutcome.Failed
            } catch (e: SecurityException) {
                SafeLogger.w(TAG, e) { "chat export target refused" }
                ExportOutcome.Failed
            }
            local.update { it.copy(working = false, outcome = outcome) }
        }
    }

    private companion object {
        const val TAG = "ChatExport"
    }
}

@Composable
fun ChatExportRoute(onBack: () -> Unit, viewModel: ChatExportViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(state.format.mimeType)) {
        viewModel.onDocument(it)
    }
    LaunchedEffect(viewModel) {
        viewModel.documentRequests.collect { request -> launcher.launch(request.suggestedName) }
    }
    ChatExportScreen(state, viewModel, onBack)
}

/** Phase 118 — export one chat as Markdown, HTML or a portable ZIP (with optional media) to a user-chosen document. */
@Composable
fun ChatExportScreen(state: ChatExportUiState, actions: ChatExportActions, onBack: () -> Unit) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_export_title), subtitle = null, onBack = onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionHeader(stringResource(R.string.groups_export_format))
            GroupsCard {
                ExportFormat.entries.forEach { format ->
                    FormatOption(format, selected = state.format == format) { actions.onFormat(format) }
                }
            }
            if (state.format == ExportFormat.ZIP) {
                GroupsCard {
                    GroupsRow(
                        title = stringResource(R.string.groups_export_media),
                        subtitle = stringResource(R.string.groups_export_media_hint),
                        icon = Icons.Rounded.PermMedia,
                        tactile = true,
                        modifier = Modifier
                            .toggleable(state.includeMedia, role = Role.Switch, onValueChange = actions::onIncludeMedia)
                            .testTag(ExportTags.MEDIA),
                    ) {
                        AetherCrystalSwitch(
                            checked = state.includeMedia,
                            onCheckedChange = actions::onIncludeMedia,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.groups_export_privacy),
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkTertiary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            )
            PrimaryPillButton(
                text = stringResource(R.string.groups_export_action),
                onClick = actions::onExport,
                busy = state.working,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag(ExportTags.EXPORT),
            )
            state.outcome?.let { Outcome(it) }
        }
    }
}

@Composable
private fun Outcome(outcome: ExportOutcome) {
    val number = NumberFormat.getIntegerInstance()
    val text = when (outcome) {
        ExportOutcome.Failed -> stringResource(R.string.groups_export_failed)
        is ExportOutcome.Done -> listOfNotNull(
            pluralStringResource(R.plurals.groups_export_done, outcome.messages, number.format(outcome.messages)),
            outcome.mediaFiles.takeIf { it > 0 }?.let {
                pluralStringResource(R.plurals.groups_export_media_done, it, number.format(it))
            },
            outcome.skippedMedia.takeIf { it > 0 }?.let {
                pluralStringResource(R.plurals.groups_export_media_missing, it, number.format(it))
            },
        ).joinToString("\n")
    }
    GroupsCard(Modifier.padding(top = 4.dp), elevated = false) {
        Text(
            text = text,
            style = AetherTheme.typography.body,
            color = if (outcome is ExportOutcome.Failed) AetherTheme.colors.error else AetherTheme.colors.inkSecondary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp).testTag(ExportTags.OUTCOME),
        )
    }
}

@Composable
private fun FormatOption(format: ExportFormat, selected: Boolean, onClick: () -> Unit) {
    val (title, hint, icon) = when (format) {
        ExportFormat.MARKDOWN -> Triple(R.string.groups_export_markdown, R.string.groups_export_markdown_hint, Icons.Rounded.Description)
        ExportFormat.HTML -> Triple(R.string.groups_export_html, R.string.groups_export_html_hint, Icons.Rounded.Language)
        ExportFormat.ZIP -> Triple(R.string.groups_export_zip, R.string.groups_export_zip_hint, Icons.Rounded.Archive)
    }
    GroupsRow(
        title = stringResource(title),
        subtitle = stringResource(hint),
        icon = icon,
        tactile = true,
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick).testTag(ExportTags.format(format)),
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = AetherTheme.colors.accent))
    }
}

object ExportTags {
    const val MEDIA = "export-media"
    const val EXPORT = "export-action"
    const val OUTCOME = "export-outcome"

    fun format(format: ExportFormat) = "export-${format.name}"
}
