package com.aether.feature.settings.diagnostics

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsNote
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import java.text.DateFormat
import java.util.Date

object DiagnosticsTestTags {
    const val OPT_IN = "diagnostics-opt-in"
    const val JSON = "diagnostics-json"
    const val SHARE = "diagnostics-share"
    const val DELETE = "diagnostics-delete"
    const val DELETE_ALL = "diagnostics-delete-all"

    fun report(id: String) = "diagnostics-report-$id"
}

@Composable
fun DiagnosticsRoute(onBack: () -> Unit, viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val chooserTitle = stringResource(R.string.settings_diagnostics_share_chooser)
    val subject = stringResource(R.string.settings_diagnostics_share_subject)
    DiagnosticsScreen(
        state = state,
        onBack = onBack,
        actions = DiagnosticsActions(
            setOptedIn = viewModel::setOptedIn,
            inspect = viewModel::inspect,
            closeInspection = viewModel::closeInspection,
            delete = viewModel::delete,
            deleteAll = viewModel::deleteAll,
            share = { item -> shareReport(context, item, subject, chooserTitle) },
        ),
    )
}

/** Screen callbacks, grouped so the screen signature stays small. */
class DiagnosticsActions(
    val setOptedIn: (Boolean) -> Unit,
    val inspect: (String) -> Unit,
    val closeInspection: () -> Unit,
    val delete: (String) -> Unit,
    val deleteAll: () -> Unit,
    val share: (CrashReportItem) -> Unit,
)

/** Hands the exact JSON shown on screen to an app the user picks; Aether itself never uploads reports. */
internal fun shareReport(context: Context, item: CrashReportItem, subject: String, chooserTitle: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, subject)
        .putExtra(Intent.EXTRA_TEXT, item.json)
    context.startActivity(Intent.createChooser(send, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

@Composable
fun DiagnosticsScreen(state: DiagnosticsUiState, onBack: () -> Unit, actions: DiagnosticsActions) {
    val inspecting = state.inspecting
    if (inspecting != null) {
        BackHandler(onBack = actions.closeInspection)
        ReportInspection(inspecting, onBack = actions.closeInspection, actions = actions)
        return
    }
    SettingsScreenScaffold(title = stringResource(R.string.settings_diagnostics_title), onBack = onBack) {
        item(key = "opt-in") {
            SettingsSection(title = null, footer = stringResource(R.string.settings_diagnostics_footer)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_diagnostics_opt_in),
                    summary = stringResource(R.string.settings_diagnostics_opt_in_summary),
                    checked = state.optedIn,
                    enabled = state.loaded,
                    onCheckedChange = actions.setOptedIn,
                    modifier = Modifier.testTag(DiagnosticsTestTags.OPT_IN),
                )
            }
        }
        item(key = "reports") {
            SettingsSection(title = stringResource(R.string.settings_diagnostics_reports)) {
                if (state.reports.isEmpty()) {
                    SettingsNote(stringResource(R.string.settings_diagnostics_empty))
                }
                state.reports.forEach { report ->
                    SettingsNavigationRow(
                        title = report.exceptionType,
                        summary = rememberDateTime(report.occurredAtEpochMillis),
                        icon = AetherIcon.Warning.image,
                        onClick = { actions.inspect(report.id) },
                        modifier = Modifier.testTag(DiagnosticsTestTags.report(report.id)),
                    )
                }
            }
        }
        if (state.reports.isNotEmpty()) {
            item(key = "delete-all") {
                SettingsSecondaryButton(
                    text = stringResource(R.string.settings_diagnostics_delete_all),
                    onClick = actions.deleteAll,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin).testTag(DiagnosticsTestTags.DELETE_ALL),
                )
            }
        }
    }
}

@Composable
private fun ReportInspection(item: CrashReportItem, onBack: () -> Unit, actions: DiagnosticsActions) {
    SettingsScreenScaffold(title = item.exceptionType, onBack = onBack) {
        item(key = "json") {
            SettingsSection(
                title = rememberDateTime(item.occurredAtEpochMillis),
                footer = stringResource(R.string.settings_diagnostics_inspect_footer),
            ) {
                SelectionContainer {
                    Text(
                        text = item.json,
                        style = AetherTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = AetherTheme.colors.ink,
                        modifier = Modifier.fillMaxWidth().padding(16.dp).testTag(DiagnosticsTestTags.JSON),
                    )
                }
            }
        }
        item(key = "actions") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsPrimaryButton(
                    text = stringResource(R.string.settings_diagnostics_share),
                    onClick = { actions.share(item) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin).testTag(DiagnosticsTestTags.SHARE),
                )
                SettingsSecondaryButton(
                    text = stringResource(R.string.settings_diagnostics_delete),
                    onClick = { actions.delete(item.id) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin).testTag(DiagnosticsTestTags.DELETE),
                )
            }
        }
    }
}

@Composable
private fun rememberDateTime(epochMillis: Long): String =
    remember(epochMillis) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMillis)) }
