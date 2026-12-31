package com.aether.feature.auth.server

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.permission.rememberPermissionGranted
import com.aether.core.media.qr.QrScanner
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title

object ServerConnectTestTags {
    const val CODE = "server-code"
    const val CONNECT = "server-connect"
    const val PROBLEM = "server-problem"
}

@Composable
fun ServerConnectRoute(onBack: () -> Unit, viewModel: ServerConnectViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(state.saved) { if (state.saved) restart(context) }
    ServerConnectScreen(state, onBack, viewModel::submit) { modifier ->
        // The camera permission is asked for only on this screen, and pasting works without it.
        var camera by rememberPermissionGranted(Manifest.permission.CAMERA)
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }
        LaunchedEffect(Unit) { if (!camera) permission.launch(Manifest.permission.CAMERA) }
        if (camera) {
            QrScanner(onScanned = viewModel::submit, modifier = modifier)
        } else {
            OpenAppSettingsButton()
        }
    }
}

@Composable
fun ServerConnectScreen(
    state: ServerConnectUiState,
    onBack: () -> Unit,
    onSubmit: (String) -> Boolean,
    scanner: @Composable (Modifier) -> Unit,
) {
    var typed by rememberSaveable { mutableStateOf("") }
    AuthPage(onBack = onBack, error = state.problem?.name) {
        Title(stringResource(R.string.server_title))
        Body(stringResource(if (state.connected) R.string.server_body_connected else R.string.server_body))
        scanner(Modifier.fillMaxWidth().aspectRatio(1f))
        AetherTextField(
            value = typed,
            onValueChange = { typed = it },
            label = stringResource(R.string.server_code_label),
            modifier = Modifier.fillMaxWidth().testTag(ServerConnectTestTags.CODE),
        )
        state.problem?.let {
            Problem(
                tag = ServerConnectTestTags.PROBLEM,
                text = stringResource(
                    when (it) {
                        ServerCodeProblem.NotACode -> R.string.server_problem_not_a_code
                        ServerCodeProblem.OtherServer -> R.string.server_problem_other_server
                    },
                ),
            )
        }
        PrimaryButton(
            text = stringResource(R.string.server_connect),
            onClick = { onSubmit(typed) },
            enabled = typed.isNotBlank(),
            tag = ServerConnectTestTags.CONNECT,
        )
    }
}

/** The network stack is built once per process, so a new server takes a new process. */
private fun restart(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(Intent.makeRestartActivityTask(launch.component))
    Runtime.getRuntime().exit(0)
}
