package com.aether.feature.settings.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.common.links.LinkAssessment
import com.aether.core.common.links.LinkRisk
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton

internal fun LinkRisk.explanationRes(): Int = when (this) {
    LinkRisk.MismatchedDisplayText -> R.string.settings_link_risk_mismatch
    LinkRisk.Homograph -> R.string.settings_link_risk_homograph
    LinkRisk.Punycode -> R.string.settings_link_risk_punycode
    LinkRisk.CredentialsInUrl -> R.string.settings_link_risk_credentials
    LinkRisk.IpAddressHost -> R.string.settings_link_risk_ip
    LinkRisk.Shortener -> R.string.settings_link_risk_shortener
    LinkRisk.Insecure -> R.string.settings_link_risk_insecure
}

/**
 * Interstitial shown before a suspicious link opens. The real destination host (ASCII form, which cannot hide
 * look-alike letters) is displayed in monospace, followed by every reason the link was flagged. "Go back" is the
 * default, visually primary action.
 */
@Composable
fun LinkWarningDialog(assessment: LinkAssessment, onOpenAnyway: () -> Unit, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    AetherDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(LINK_WARNING_TAG),
        icon = { Icon(AetherIcon.Warning.image, contentDescription = null, tint = colors.alert) },
        title = { Text(stringResource(R.string.settings_link_warning_title), style = AetherTheme.typography.title, color = colors.ink) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(stringResource(R.string.settings_link_warning_body), style = AetherTheme.typography.body, color = colors.inkSecondary)
                assessment.host?.let { host ->
                    Text(
                        stringResource(R.string.settings_link_warning_destination, host),
                        style = AetherTheme.typography.code,
                        color = colors.ink,
                    )
                }
                val shownAs = assessment.displayHost
                if (shownAs != null && shownAs != assessment.host) {
                    Text(
                        stringResource(R.string.settings_link_warning_appears_as, shownAs),
                        style = AetherTheme.typography.bodySmall,
                        color = colors.inkSecondary,
                    )
                }
                assessment.risks.forEach { risk ->
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("•", color = colors.alert, style = AetherTheme.typography.body)
                        Text(stringResource(risk.explanationRes()), style = AetherTheme.typography.bodySmall, color = colors.ink)
                    }
                }
            }
        },
        confirmButton = {
            SettingsPrimaryButton(text = stringResource(R.string.settings_link_warning_go_back), onClick = onDismiss)
        },
        dismissButton = {
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_link_warning_open_anyway),
                onClick = onOpenAnyway,
                modifier = Modifier.padding(end = 4.dp).testTag(LINK_OPEN_ANYWAY_TAG),
            )
        },
    )
}

const val LINK_WARNING_TAG = "link-warning-dialog"
const val LINK_OPEN_ANYWAY_TAG = "link-open-anyway"
