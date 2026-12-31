package com.aether.feature.groups.export

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.export.ChatExporter
import com.aether.core.sync.export.ExportFormat
import com.aether.core.sync.export.ExportOptions
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageNote
import com.aether.feature.groups.common.SwitchRow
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
        viewModel.documentRequests.collect { request ->
            // A device without a file manager has nothing to create the document with.
            runCatching { launcher.launch(request.suggestedName) }
                .onFailure { if (it !is ActivityNotFoundException) throw it }
        }
    }
    ChatExportScreen(state, viewModel, onBack)
}

/** Phase 118 — export one chat as Markdown, HTML or a portable ZIP (with optional media) to a user-chosen document. */
@Composable
fun ChatExportScreen(state: ChatExportUiState, actions: ChatExportActions, onBack: () -> Unit) {
    AetherPage(title = stringResource(R.string.groups_export_title), onBack = onBack) {
        item(key = "formats") {
            Column(Modifier.selectableGroup()) {
                SectionTitle(stringResource(R.string.groups_export_format))
                ExportFormat.entries.forEach { format ->
                    FormatOption(format, selected = state.format == format) { actions.onFormat(format) }
                }
            }
        }
        if (state.format == ExportFormat.ZIP) {
            item(key = "media") {
                SwitchRow(
                    title = stringResource(R.string.groups_export_media),
                    subtitle = stringResource(R.string.groups_export_media_hint),
                    icon = AetherIcon.Photo.image,
                    checked = state.includeMedia,
                    onChange = actions::onIncludeMedia,
                    modifier = Modifier.animateItem().padding(top = 18.dp).testTag(ExportTags.MEDIA),
                )
            }
        }
        item(key = "export") {
            Column {
                PageNote(stringResource(R.string.groups_export_privacy))
                PageButton(
                    text = stringResource(R.string.groups_export_action),
                    onClick = actions::onExport,
                    busy = state.working,
                    modifier = Modifier.testTag(ExportTags.EXPORT),
                )
                state.outcome?.let { Outcome(it) }
            }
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
    PageNote(
        text,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(ExportTags.OUTCOME),
        color = if (outcome is ExportOutcome.Failed) AetherTheme.colors.error else AetherTheme.colors.ink,
    )
}

@Composable
private fun FormatOption(format: ExportFormat, selected: Boolean, onClick: () -> Unit) {
    val (title, hint, icon) = when (format) {
        ExportFormat.MARKDOWN -> Triple(R.string.groups_export_markdown, R.string.groups_export_markdown_hint, AetherIcon.Document.image)
        ExportFormat.HTML -> Triple(R.string.groups_export_html, R.string.groups_export_html_hint, AetherIcon.Globe.image)
        ExportFormat.ZIP -> Triple(R.string.groups_export_zip, R.string.groups_export_zip_hint, AetherIcon.Archive.image)
    }
    GroupsRow(
        title = stringResource(title),
        subtitle = stringResource(hint),
        icon = icon,
        checked = selected,
        role = Role.RadioButton,
        onClick = onClick,
        modifier = Modifier.testTag(ExportTags.format(format)),
        trailing = { SelectionBead(selected) },
    )
}

object ExportTags {
    const val MEDIA = "export-media"
    const val EXPORT = "export-action"
    const val OUTCOME = "export-outcome"

    fun format(format: ExportFormat) = "export-${format.name}"
}
