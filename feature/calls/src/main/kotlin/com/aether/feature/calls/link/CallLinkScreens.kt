package com.aether.feature.calls.link

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.common.navigation.CallLink
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.calls.R
import com.aether.feature.calls.group.GroupCallRoute

@Composable
fun NewCallLinkRoute(onOpen: (CallLink) -> Unit, onBack: () -> Unit, viewModel: NewCallLinkViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    NewCallLinkScreen(
        state = state,
        actions = NewCallLinkActions(
            onVideo = viewModel::setVideo,
            onCreate = viewModel::create,
            onDelete = viewModel::delete,
            onOpen = { state.link?.let(onOpen) },
            onShare = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, state.url)
                context.startActivity(Intent.createChooser(send, null))
            },
            onCopy = { copy(context, state.url) },
        ),
        onBack = onBack,
    )
}

/** Whoever has the link can join, so the clipboard preview hides it. */
private fun copy(context: Context, url: String) {
    val clip = ClipData.newPlainText(context.getString(R.string.call_link_title), url)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    // From Android 13 the system says so itself.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.call_link_copied, Toast.LENGTH_SHORT).show()
    }
}

class NewCallLinkActions(
    val onVideo: (Boolean) -> Unit = {},
    val onCreate: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onOpen: () -> Unit = {},
    val onShare: () -> Unit = {},
    val onCopy: () -> Unit = {},
)

@Composable
fun NewCallLinkScreen(state: NewCallLinkUi, actions: NewCallLinkActions, onBack: () -> Unit) {
    LinkPage(stringResource(R.string.call_link_new), onBack) {
        Text(stringResource(R.string.call_link_new_body), style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
        if (state.link == null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(state.video, role = Role.Switch, onValueChange = actions.onVideo),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.call_link_video),
                    Modifier.weight(1f),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.ink,
                )
                Switch(checked = state.video, onCheckedChange = null)
            }
            Button(onClick = actions.onCreate, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.call_link_create))
            }
        } else {
            Text(state.url, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.ink)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = actions.onShare, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.call_link_share)) }
                OutlinedButton(onClick = actions.onCopy, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.call_link_copy)) }
            }
            OutlinedButton(onClick = actions.onOpen, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.call_link_open)) }
            TextButton(onClick = actions.onDelete, enabled = !state.busy) { Text(stringResource(R.string.call_link_delete)) }
        }
        if (state.failed) Text(stringResource(R.string.call_link_failed), color = AetherTheme.colors.ink)
    }
}

@Composable
fun JoinCallLinkRoute(token: String, key: String, onBack: () -> Unit, viewModel: JoinCallLinkViewModel = hiltViewModel()) {
    LaunchedEffect(token, key) { viewModel.open(token, key) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val title = stringResource(R.string.call_link_title)
    when (val current = state) {
        is JoinCallLinkUi.Joining -> GroupCallRoute(target = current.target, video = current.video, onFinished = onBack)
        else -> JoinCallLinkScreen(current, onJoin = { viewModel.join(title, it) }, onRetry = viewModel::load, onBack = onBack)
    }
}

/** Shown before joining, so that nobody is heard or seen in a stranger's call by opening a link. */
@Composable
fun JoinCallLinkScreen(state: JoinCallLinkUi, onJoin: (video: Boolean) -> Unit, onRetry: () -> Unit, onBack: () -> Unit) {
    LinkPage(stringResource(R.string.call_link_title), onBack) {
        when (state) {
            JoinCallLinkUi.Loading, is JoinCallLinkUi.Joining -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            JoinCallLinkUi.Gone -> Text(stringResource(R.string.call_link_gone), color = AetherTheme.colors.ink)
            JoinCallLinkUi.Failed -> {
                Text(stringResource(R.string.call_link_failed), color = AetherTheme.colors.ink)
                Button(onClick = onRetry) { Text(stringResource(R.string.call_link_retry)) }
            }
            is JoinCallLinkUi.Ready -> {
                Text(
                    state.creator?.let { stringResource(R.string.call_link_from, it) } ?: stringResource(R.string.call_link_from_unknown),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.ink,
                )
                Text(
                    if (state.participants == 0) {
                        stringResource(R.string.call_link_nobody)
                    } else {
                        pluralStringResource(R.plurals.call_link_people, state.participants, state.participants)
                    },
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.inkSecondary,
                )
                if (state.video) {
                    Button(onClick = { onJoin(true) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.call_link_join_video))
                    }
                }
                OutlinedButton(onClick = { onJoin(false) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.call_link_join_voice))
                }
            }
        }
    }
}

@Composable
private fun LinkPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AetherScaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.history_back), tint = AetherTheme.colors.ink)
                }
                Text(
                    title,
                    style = AetherTheme.typography.title,
                    color = AetherTheme.colors.ink,
                    modifier = Modifier.padding(horizontal = 12.dp).semantics { heading() },
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}
