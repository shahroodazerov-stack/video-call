package com.aether.feature.settings.network

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.network.nqe.LinkTransport
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.relay.ConnectionState
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun NetworkLabRoute(
    onBack: () -> Unit,
    onOpenStealthBridges: () -> Unit = {},
    viewModel: NetworkLabViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    NetworkLabScreen(state, onProbe = viewModel::runProbes, onOpenStealthBridges = onOpenStealthBridges, onBack = onBack)
}

/** Live network diagnostics: the adaptive profile, what it is computed from, the relay link and a manual probe. */
@Composable
fun NetworkLabScreen(
    state: NetworkLabUi,
    onProbe: () -> Unit,
    onBack: () -> Unit,
    onOpenStealthBridges: () -> Unit = {},
) {
    val unknown = stringResource(R.string.settings_network_lab_unknown)
    SettingsScreenScaffold(title = stringResource(R.string.settings_root_network_lab), onBack = onBack) {
        item(key = "stealth") {
            SettingsSection(title = null) {
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_stealth_title),
                    summary = stringResource(R.string.settings_stealth_summary),
                    icon = AetherIcon.EyeOff.image,
                    onClick = onOpenStealthBridges,
                    modifier = Modifier.testTag("network-lab-stealth-bridges"),
                )
            }
        }
        item(key = "profile") {
            SettingsSection(title = null, footer = stringResource(R.string.settings_network_lab_footer)) {
                SettingsInfoRow(
                    stringResource(R.string.settings_network_lab_profile),
                    stringResource(profileLabel(state.profile)),
                    valueColor = if (state.profile == NetworkProfile.SURVIVAL_2G) AetherTheme.colors.error else AetherTheme.colors.ink,
                    modifier = Modifier.testTag("network-lab-profile"),
                )
                val link = state.metrics.link
                SettingsInfoRow(stringResource(R.string.settings_network_lab_link), transportLabel(link.transport, link.notMetered))
                SettingsInfoRow(
                    stringResource(R.string.settings_network_lab_throughput),
                    state.metrics.throughputKbps?.let { "${it.roundToInt()} کیلوبیت بر ثانیه" } ?: unknown,
                )
                SettingsInfoRow(
                    stringResource(R.string.settings_network_lab_rtt),
                    state.metrics.rttMillis?.let { "${it.roundToInt()} میلی‌ثانیه" } ?: unknown,
                )
                SettingsInfoRow(
                    stringResource(R.string.settings_network_lab_loss),
                    state.metrics.lossRatio?.let { String.format(Locale.ROOT, "%.1f ٪", it * PERCENT) } ?: unknown,
                )
            }
        }
        item(key = "relay") {
            SettingsSection(title = stringResource(R.string.settings_network_lab_relay)) {
                SettingsInfoRow(stringResource(R.string.settings_network_lab_connection), connectionLabel(state.connection))
                SettingsInfoRow(stringResource(R.string.settings_network_lab_queued), state.queuedFrames.toString())
            }
        }
        item(key = "probe") {
            SettingsSection(title = stringResource(R.string.settings_network_lab_probe_title)) {
                state.samples.forEach { sample ->
                    SettingsInfoRow(
                        stringResource(R.string.settings_network_lab_probe_n, sample.index),
                        sample.rttMillis?.let { "$it میلی‌ثانیه" } ?: stringResource(R.string.settings_network_lab_probe_lost),
                    )
                }
                SettingsPrimaryButton(
                    text = stringResource(
                        if (state.probing) R.string.settings_network_lab_probing else R.string.settings_network_lab_probe,
                    ),
                    onClick = onProbe,
                    enabled = !state.probing,
                    modifier = Modifier.padding(horizontal = SettingsMargin, vertical = 8.dp).fillMaxWidth().testTag("network-lab-probe"),
                )
            }
        }
    }
}

private fun profileLabel(profile: NetworkProfile): Int = when (profile) {
    NetworkProfile.OFFLINE -> R.string.settings_network_lab_offline
    NetworkProfile.SURVIVAL_2G -> R.string.settings_network_lab_2g
    NetworkProfile.CONSTRAINED_3G -> R.string.settings_network_lab_3g
    NetworkProfile.STANDARD_4G -> R.string.settings_network_lab_4g
    NetworkProfile.UNLIMITED_WIFI -> R.string.settings_network_lab_wifi
}

@Composable
private fun transportLabel(transport: LinkTransport, notMetered: Boolean): String {
    val name = when (transport) {
        LinkTransport.NONE -> stringResource(R.string.settings_network_lab_offline)
        LinkTransport.WIFI -> "بی‌سیم"
        LinkTransport.CELLULAR -> stringResource(R.string.settings_network_lab_cellular)
        LinkTransport.ETHERNET -> "شبکه سیمی"
        LinkTransport.BLUETOOTH -> "ارتباط نزدیک"
        LinkTransport.VPN -> "شبکه خصوصی"
        LinkTransport.OTHER -> stringResource(R.string.settings_network_lab_unknown)
    }
    if (transport == LinkTransport.NONE) return name
    val metering = stringResource(if (notMetered) R.string.settings_network_lab_unmetered else R.string.settings_network_lab_metered)
    return "$name · $metering"
}

@Composable
private fun connectionLabel(state: ConnectionState): String = when (state) {
    ConnectionState.Offline -> stringResource(R.string.settings_network_lab_offline)
    ConnectionState.Stopped -> stringResource(R.string.settings_network_lab_stopped)
    is ConnectionState.Connecting -> stringResource(R.string.settings_network_lab_connecting, state.attempt)
    is ConnectionState.Connected -> stringResource(R.string.settings_network_lab_connected, relayTransportName(state.transport.name))
    is ConnectionState.WaitingToRetry -> stringResource(R.string.settings_network_lab_retry, (state.delayMillis / MILLIS).toInt())
    is ConnectionState.CircuitOpen -> stringResource(R.string.settings_network_lab_circuit, (state.remainingMillis / MILLIS).toInt())
}

private fun relayTransportName(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
    "quic", "http3" -> "گذرگاه سریع"
    "stealth", "reality", "cdn", "bridge" -> "مسیر پنهان"
    "tcp", "tls", "websocket" -> "مسیر امن"
    else -> "مسیر رمزنگاری‌شده"
}

private const val PERCENT = 100
private const val MILLIS = 1_000L
