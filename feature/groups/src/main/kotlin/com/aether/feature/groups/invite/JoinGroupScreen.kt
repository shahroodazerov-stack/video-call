package com.aether.feature.groups.invite

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.JoinState
import com.aether.feature.groups.R
import com.aether.feature.groups.common.PageButton

@Composable
fun JoinGroupRoute(onBack: () -> Unit, onOpenGroup: (String) -> Unit, viewModel: JoinGroupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    JoinGroupScreen(state, onBack, onRequest = viewModel::onRequestJoin, onOpenGroup = onOpenGroup, snackbar = snackbar)
}

/** Phase 112 — asking to join from a link or QR code; turns into "Open group" once an admin admitted us. */
@Composable
fun JoinGroupScreen(
    state: JoinGroupUiState,
    onBack: () -> Unit,
    onRequest: () -> Unit,
    onOpenGroup: (String) -> Unit,
    snackbar: SnackbarHostState,
) {
    AetherScaffold(
        topBar = { AetherHeader(title = stringResource(R.string.groups_join_title), onBack = onBack) },
        overlay = { AetherSnackbarHost(snackbar) },
    ) { padding ->
        val body = when {
            !state.valid -> R.string.groups_join_invalid
            state.joinState == JoinState.REQUESTED -> R.string.groups_join_requested
            else -> R.string.groups_join_body
        }
        Doorway(AetherIcon.Communities, stringResource(body), Modifier.padding(padding)) {
            val groupId = state.groupId
            if (!state.valid || groupId == null) return@Doorway
            when (state.joinState) {
                JoinState.JOINED -> PageButton(
                    stringResource(R.string.groups_join_open),
                    onClick = { onOpenGroup(groupId) },
                    modifier = Modifier.testTag(InviteTags.JOIN),
                )
                JoinState.IDLE -> PageButton(
                    stringResource(R.string.groups_join_request),
                    onClick = onRequest,
                    busy = state.working,
                    modifier = Modifier.testTag(InviteTags.JOIN),
                )
                else -> Unit
            }
        }
    }
}

/** What stands in front of a place one is not in yet: a closed bubble, what is behind it, and the way in. */
@Composable
internal fun Doorway(icon: AetherIcon, text: String, modifier: Modifier = Modifier, action: @Composable () -> Unit) {
    Column(
        modifier.fillMaxSize().padding(horizontal = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            BubbleSatellites(around = DOOR)
            PlayBubble(size = DOOR, seed = 5.2f) {
                Icon(icon.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(56.dp))
            }
        }
        Text(
            text,
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
        )
        action()
    }
}

private val DOOR = 208.dp
