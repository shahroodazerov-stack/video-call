package com.aether.feature.auth.link

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.permission.rememberPermissionGranted
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.qr.QrCodeImage
import com.aether.core.media.qr.QrScanner
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title

object LinkDeviceTestTags {
    const val SCANNER = "link-scanner"
    const val QR = "link-qr"
    const val CODE = "link-code"
    const val MATCH = "link-match"
    const val MISMATCH = "link-mismatch"
    const val DONE = "link-done"
    const val RETRY = "link-retry"
    const val ERROR = "link-error"
}

class LinkDeviceActions(
    val onBack: () -> Unit,
    val onConfirm: () -> Unit,
    val onMismatch: () -> Unit,
    val onRetry: () -> Unit,
    val onDone: () -> Unit,
)

@Composable
fun LinkDeviceRoute(onBack: () -> Unit, onFinished: () -> Unit, viewModel: LinkDeviceViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var cameraGranted by rememberPermissionGranted(Manifest.permission.CAMERA)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }
    if (state.approving && !cameraGranted) LaunchedEffect(Unit) { permission.launch(Manifest.permission.CAMERA) }
    val actions = remember(viewModel) {
        LinkDeviceActions(onBack, viewModel::onConfirm, viewModel::onMismatch, viewModel::onRetry, onFinished)
    }
    LinkDeviceScreen(state, actions) { modifier ->
        if (cameraGranted) {
            QrScanner(onScanned = viewModel::onScanned, modifier = modifier)
        } else {
            Column(modifier.padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Body(stringResource(R.string.link_camera_denied))
                OpenAppSettingsButton()
            }
        }
    }
}

/** Phase 164 — primary: scan and approve; companion: show the QR code, then compare verification codes. */
@Composable
fun LinkDeviceScreen(state: LinkDeviceUiState, actions: LinkDeviceActions, scanner: @Composable (Modifier) -> Unit) {
    val colors = AetherTheme.colors
    Column(Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding()) {
        IconButton(onClick = actions.onBack, modifier = Modifier.padding(4.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.link_back), tint = colors.ink)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val step = state.step) {
                LinkStep.Scanning -> {
                    Title(stringResource(R.string.link_scan_title))
                    Body(stringResource(R.string.link_scan_body))
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(24.dp)).background(colors.surfaceElevated)
                            .testTag(LinkDeviceTestTags.SCANNER),
                    ) { scanner(Modifier.fillMaxSize()) }
                }
                LinkStep.Working -> Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = colors.accent)
                }
                is LinkStep.Approved -> {
                    Title(stringResource(R.string.link_approved_title))
                    Body(stringResource(R.string.link_approved_body))
                    Code(step.code)
                    PrimaryButton(
                        stringResource(R.string.link_done),
                        enabled = true,
                        tag = LinkDeviceTestTags.DONE,
                        onClick = actions.onDone,
                    )
                }
                is LinkStep.ShowQr -> {
                    Title(stringResource(R.string.link_join_title))
                    Body(stringResource(R.string.link_join_body))
                    QrCodeImage(
                        text = step.qr,
                        dark = Color(DARK_MODULES),
                        light = Color.White,
                        contentDescription = stringResource(R.string.link_join_qr_description),
                        modifier = Modifier.align(Alignment.CenterHorizontally).size(240.dp).clip(RoundedCornerShape(20.dp))
                            .testTag(LinkDeviceTestTags.QR),
                    )
                }
                is LinkStep.Confirm -> {
                    Title(stringResource(R.string.link_confirm_title))
                    Body(stringResource(R.string.link_confirm_body))
                    Code(step.code)
                    PrimaryButton(
                        stringResource(R.string.link_confirm_match),
                        enabled = true,
                        tag = LinkDeviceTestTags.MATCH,
                        onClick = actions.onConfirm,
                    )
                    OutlinedButton(
                        onClick = actions.onMismatch,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(LinkDeviceTestTags.MISMATCH),
                    ) { Text(stringResource(R.string.link_confirm_mismatch), color = colors.error) }
                }
                LinkStep.Linked -> {
                    Title(stringResource(R.string.link_linked_title))
                    Body(stringResource(R.string.link_linked_body))
                    PrimaryButton(
                        stringResource(R.string.link_open_chats),
                        enabled = true,
                        tag = LinkDeviceTestTags.DONE,
                        onClick = actions.onDone,
                    )
                }
                is LinkStep.Failed -> {
                    Title(stringResource(R.string.link_failed_title))
                    Text(
                        stringResource(step.reason.message()),
                        style = AetherTheme.typography.body,
                        color = colors.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(LinkDeviceTestTags.ERROR),
                    )
                    PrimaryButton(
                        stringResource(R.string.link_retry),
                        enabled = true,
                        tag = LinkDeviceTestTags.RETRY,
                        onClick = actions.onRetry,
                    )
                }
            }
        }
    }
}

@Composable
private fun Code(code: String) {
    val spaced = code.chunked(CODE_GROUP).joinToString(" ")
    val description = stringResource(R.string.link_code_description, code.toList().joinToString(" "))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Text(
            spaced,
            style = AetherTheme.typography.display,
            color = AetherTheme.colors.ink,
            modifier = Modifier.semantics { contentDescription = description }.testTag(LinkDeviceTestTags.CODE),
        )
    }
}

private fun LinkFailure.message(): Int = when (this) {
    LinkFailure.NotALinkCode -> R.string.link_failed_not_a_code
    LinkFailure.Network -> R.string.link_failed_network
    LinkFailure.Expired -> R.string.link_failed_expired
    LinkFailure.Rejected -> R.string.link_failed_rejected
}

private const val CODE_GROUP = 3
private const val DARK_MODULES = 0xFF0B1020
