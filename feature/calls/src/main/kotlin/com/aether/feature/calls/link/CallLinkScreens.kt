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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.common.navigation.CallLink
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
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

@Immutable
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
            AetherCeramicCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.call_link_video),
                        Modifier.weight(1f),
                        style = AetherTheme.typography.bodyEmphasis,
                        color = AetherTheme.colors.ink,
                    )
                    AetherCrystalSwitch(checked = state.video, onCheckedChange = actions.onVideo)
                }
            }
            AetherCrystalButton(
                text = stringResource(R.string.call_link_create),
                onClick = actions.onCreate,
                enabled = !state.busy,
                loading = state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            AetherCeramicCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
                Text(
                    state.url,
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.ink,
                    modifier = Modifier.padding(16.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AetherCrystalButton(
                    text = stringResource(R.string.call_link_share),
                    onClick = actions.onShare,
                    modifier = Modifier.weight(1f),
                )
                AetherSecondaryCeramicButton(
                    text = stringResource(R.string.call_link_copy),
                    onClick = actions.onCopy,
                    modifier = Modifier.weight(1f),
                )
            }
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.call_link_open),
                onClick = actions.onOpen,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = actions.onDelete, enabled = !state.busy) {
                Text(stringResource(R.string.call_link_delete), color = AetherTheme.colors.error)
            }
        }
        if (state.failed) Text(stringResource(R.string.call_link_failed), color = AetherTheme.colors.error)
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
            JoinCallLinkUi.Loading, is JoinCallLinkUi.Joining -> CircularProgressIndicator(
                color = AetherTheme.colors.accent,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            JoinCallLinkUi.Gone -> AetherCeramicCard(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.call_link_gone), color = AetherTheme.colors.ink, modifier = Modifier.padding(16.dp))
            }
            JoinCallLinkUi.Failed -> {
                Text(stringResource(R.string.call_link_failed), color = AetherTheme.colors.ink)
                AetherCrystalButton(text = stringResource(R.string.call_link_retry), onClick = onRetry)
            }
            is JoinCallLinkUi.Ready -> {
                AetherCeramicCard(Modifier.fillMaxWidth(), elevated = true) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            state.creator?.let { stringResource(R.string.call_link_from, it) }
                                ?: stringResource(R.string.call_link_from_unknown),
                            style = AetherTheme.typography.bodyEmphasis,
                            color = AetherTheme.colors.ink,
                        )
                        Text(
                            if (state.participants == 0) {
                                stringResource(R.string.call_link_nobody)
                            } else {
                                pluralStringResource(R.plurals.call_link_people, state.participants, state.participants)
                            },
                            style = AetherTheme.typography.bodySmall,
                            color = AetherTheme.colors.inkSecondary,
                        )
                    }
                }
                if (state.video) {
                    AetherCrystalButton(
                        text = stringResource(R.string.call_link_join_video),
                        onClick = { onJoin(true) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                AetherSecondaryCeramicButton(
                    text = stringResource(R.string.call_link_join_voice),
                    onClick = { onJoin(false) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun LinkPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = AetherTheme.colors
    AetherScaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            AetherGlassSurface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                shape = RoundedCornerShape(28.dp),
                border = colors.specularHighlight.copy(alpha = 0.28f),
                shadowElevation = 6.dp,
            ) {
                Row(
                    Modifier.heightIn(min = 56.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AetherOrbButton(
                        onClick = onBack,
                        contentDescription = stringResource(R.string.history_back),
                        size = 42.dp,
                        style = OrbStyle.SmokedGlass,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = null,
                            tint = colors.ink,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        title,
                        style = AetherTheme.typography.title,
                        color = colors.ink,
                        modifier = Modifier.semantics { heading() },
                    )
                }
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
