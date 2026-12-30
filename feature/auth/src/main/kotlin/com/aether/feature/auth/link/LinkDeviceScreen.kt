package com.aether.feature.auth.link

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedCounter
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.permission.rememberPermissionGranted
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.qr.QrCodeImage
import com.aether.core.media.qr.QrScanner
import com.aether.feature.auth.R
import com.aether.feature.auth.contacts.CodeTile
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.Centered
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title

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

@Stable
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
    AuthPage(onBack = actions.onBack) { LinkStepContent(step = state.step, actions = actions, scanner = scanner) }
}

@Composable
private fun ColumnScope.LinkStepContent(
    step: LinkStep,
    actions: LinkDeviceActions,
    scanner: @Composable (Modifier) -> Unit,
) {
    when (step) {
        LinkStep.Scanning -> {
            Title(stringResource(R.string.link_scan_title))
            Body(stringResource(R.string.link_scan_body))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(36.dp))
                    .background(AetherTheme.colors.surfaceElevated)
                    .testTag(LinkDeviceTestTags.SCANNER),
            ) { scanner(Modifier.fillMaxSize()) }
        }
        LinkStep.Working -> Centered(Modifier.padding(vertical = 96.dp)) { BubbleLoader(width = 84.dp) }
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
            Centered(Modifier.padding(top = 16.dp)) {
                CodeTile(step.qr, stringResource(R.string.link_join_qr_description), Modifier.testTag(LinkDeviceTestTags.QR))
            }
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
            AetherQuietButton(
                text = stringResource(R.string.link_confirm_mismatch),
                onClick = actions.onMismatch,
                modifier = Modifier.fillMaxWidth().testTag(LinkDeviceTestTags.MISMATCH),
            )
        }
        LinkStep.Linked -> {
            Centered(Modifier.padding(top = 24.dp, bottom = 12.dp)) {
                PlayBubble(size = 196.dp, seed = 7.1f) {
                    Icon(AetherIcon.Check.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(64.dp))
                }
            }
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
            Problem(stringResource(step.reason.message()), LinkDeviceTestTags.ERROR)
            PrimaryButton(
                stringResource(R.string.link_retry),
                enabled = true,
                tag = LinkDeviceTestTags.RETRY,
                onClick = actions.onRetry,
            )
        }
    }
}

/** Six digits to compare with the other screen, too big to misread. */
@Composable
private fun Code(code: String) {
    val description = stringResource(R.string.link_code_description, code.toList().joinToString(" "))
    Centered(Modifier.padding(vertical = 18.dp)) {
        SculptedCounter(
            code.chunked(CODE_GROUP).joinToString(" "),
            size = 60.sp,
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
