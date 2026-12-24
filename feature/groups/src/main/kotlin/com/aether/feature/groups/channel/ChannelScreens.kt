package com.aether.feature.groups.channel

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsEmptyState
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import java.text.NumberFormat

@Composable
fun ChannelRoute(
    onBack: () -> Unit,
    onOpenThread: (chatId: String, rootId: String) -> Unit,
    onJoinDiscussion: (inviteCode: String) -> Unit,
    onOpenChat: (chatId: String, postId: String?) -> Unit,
    viewModel: ChannelViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.navigationEvents.collect { event ->
            when (event) {
                is ChannelNavigation.Thread -> onOpenThread(event.chatId, event.rootId)
                is ChannelNavigation.Chat -> onOpenChat(event.chatId, event.postId)
                is ChannelNavigation.JoinDiscussion -> onJoinDiscussion(event.inviteCode)
            }
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    ChannelScreen(state, viewModel, onBack, snackbar, onShare = { link ->
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
        context.startActivity(Intent.createChooser(send, null))
    })
}

/** Phase 114 — channel feed: posts with views and reactions, owner composer, subscribe/unsubscribe. */
@Composable
fun ChannelScreen(
    state: ChannelUiState,
    actions: ChannelActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    onShare: (String) -> Unit,
) {
    val subtitle = if (state.known) {
        val count = pluralStringResource(
            R.plurals.groups_channel_subscribers,
            state.subscribers.toPluralQuantity(),
            NumberFormat.getIntegerInstance().format(state.subscribers),
        )
        // First-strong isolates keep "@handle" readable inside right-to-left layouts.
        listOfNotNull(state.handle?.let { "\u2068@$it\u2069" }, count).joinToString(" · ")
    } else {
        null
    }
    AetherScaffold(
        topBar = {
            GroupsTopBar(title = state.name, subtitle = subtitle, onBack = onBack) {
                state.link?.let { link ->
                    IconButton(onClick = { onShare(link) }, modifier = Modifier.testTag(ChannelTags.SHARE)) {
                        Icon(
                            Icons.Rounded.Share,
                            contentDescription = stringResource(R.string.groups_channel_share),
                            tint = AetherTheme.colors.ink,
                        )
                    }
                }
            }
        },
        bottomBar = { if (state.isOwner) OwnerComposer(state, actions) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        when {
            state.loading -> Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            !state.known -> NotSubscribed(state, actions, Modifier.padding(padding))
            else -> LazyColumn(Modifier.fillMaxSize().testTag(ChannelTags.LIST), contentPadding = padding) {
                item(key = "header") { Header(state, actions) }
                if (state.posts.isEmpty()) {
                    item(key = "empty") {
                        GroupsEmptyState(stringResource(R.string.groups_channel_empty), stringResource(R.string.groups_channel_privacy))
                    }
                }
                items(state.posts, key = { it.id }) { post -> PostCard(post, interactive = state.subscribed || state.isOwner, actions) }
            }
        }
    }
}

@Composable
private fun Header(state: ChannelUiState, actions: ChannelActions) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
        state.description?.let { Text(it, style = AetherTheme.typography.body, color = AetherTheme.colors.ink) }
        Spacer(Modifier.size(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Lock, contentDescription = null, tint = AetherTheme.colors.inkTertiary, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(R.string.groups_channel_privacy),
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.inkTertiary,
            )
        }
        if (state.subscribed && !state.isOwner) {
            TextButton(onClick = actions::onUnsubscribe, modifier = Modifier.testTag(ChannelTags.UNSUBSCRIBE)) {
                Text(stringResource(R.string.groups_channel_unsubscribe), color = AetherTheme.colors.error)
            }
        }
    }
}

@Composable
private fun NotSubscribed(state: ChannelUiState, actions: ChannelActions, modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val text = when {
            state.pending -> R.string.groups_channel_pending
            state.canSubscribe -> R.string.groups_channel_privacy
            else -> R.string.groups_channel_unknown
        }
        Text(stringResource(text), style = AetherTheme.typography.body, color = AetherTheme.colors.ink)
        Spacer(Modifier.size(24.dp))
        if (state.canSubscribe && !state.pending) {
            PrimaryPillButton(
                stringResource(R.string.groups_channel_subscribe),
                onClick = actions::onSubscribe,
                busy = state.working,
                modifier = Modifier.testTag(ChannelTags.SUBSCRIBE),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PostCard(post: ChannelPostUi, interactive: Boolean, actions: ChannelActions) {
    val colors = AetherTheme.colors
    val open = stringResource(R.string.groups_channel_open_post)
    GroupsCard(
        Modifier.padding(vertical = 5.dp).testTag(ChannelTags.post(post.id))
            .clickable(onClickLabel = open) { actions.onOpenChat(post.id) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (post.body.isNotEmpty()) Text(post.body, style = AetherTheme.typography.body, color = colors.ink)
            if (post.hasMore) Text(open, style = AetherTheme.typography.label, color = colors.accent)
            Spacer(Modifier.size(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                post.reactions.forEach { chip ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.hairline)
                            .clickable(enabled = interactive) { actions.onReact(post.id, chip.emoji) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) { Text("${chip.emoji} ${chip.count}", style = AetherTheme.typography.label, color = colors.ink) }
                }
                if (interactive) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.hairline)
                            .clickable { actions.onReact(post.id, QUICK_REACTION) }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag(ChannelTags.react(post.id)),
                    ) { Text("+ $QUICK_REACTION", style = AetherTheme.typography.label, color = colors.inkSecondary) }
                }
            }
            Spacer(Modifier.size(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Visibility, contentDescription = null, tint = colors.inkTertiary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    pluralStringResource(
                        R.plurals.groups_channel_views,
                        post.views,
                        NumberFormat.getIntegerInstance().format(post.views),
                    ) + " · " + post.time,
                    style = AetherTheme.typography.caption,
                    color = colors.inkTertiary,
                    modifier = Modifier.weight(1f),
                )
                if (post.hasComments) {
                    TextButton(onClick = { actions.onComments(post.id) }, modifier = Modifier.testTag(ChannelTags.comments(post.id))) {
                        Icon(Icons.Rounded.ChatBubbleOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.groups_channel_comments))
                    }
                }
            }
        }
    }
}

@Composable
private fun OwnerComposer(state: ChannelUiState, actions: ChannelActions) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
        GroupsTextField(
            state.draft,
            actions::onDraft,
            stringResource(R.string.groups_channel_draft),
            modifier = Modifier.weight(1f),
            singleLine = false,
            maxLines = 5,
            fieldTag = ChannelTags.DRAFT,
        )
        IconButton(onClick = { actions.onOpenChat(null) }, modifier = Modifier.testTag(ChannelTags.ATTACH)) {
            Icon(
                Icons.Rounded.AttachFile,
                contentDescription = stringResource(R.string.groups_channel_post_media),
                tint = AetherTheme.colors.accent,
            )
        }
        IconButton(
            onClick = actions::onPublish,
            enabled = state.draft.isNotBlank() && !state.working,
            modifier = Modifier.testTag(ChannelTags.PUBLISH),
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.Send,
                contentDescription = stringResource(R.string.groups_channel_publish),
                tint = AetherTheme.colors.accent,
            )
        }
    }
}

@Composable
fun CreateChannelRoute(onBack: () -> Unit, onCreated: (String) -> Unit, viewModel: CreateChannelViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(viewModel) { viewModel.createdEvents.collect(onCreated) }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    CreateChannelScreen(state, viewModel, onBack, snackbar)
}

@Composable
fun CreateChannelScreen(state: CreateChannelUiState, actions: CreateChannelActions, onBack: () -> Unit, snackbar: SnackbarHostState) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_channel_new), onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item(key = "fields") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GroupsTextField(state.name, actions::onName, stringResource(R.string.groups_channel_name), fieldTag = ChannelTags.NAME)
                    GroupsTextField(
                        state.description,
                        actions::onDescription,
                        stringResource(R.string.groups_channel_description),
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                    )
                    GroupsTextField(
                        state.handle,
                        actions::onHandle,
                        stringResource(R.string.groups_channel_handle),
                        fieldTag = ChannelTags.HANDLE,
                    )
                }
            }
            item(key = "discussion") {
                SectionHeader(stringResource(R.string.groups_channel_comments))
                GroupsCard {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(value = state.withDiscussion, role = Role.Switch, onValueChange = actions::onDiscussion)
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .testTag(ChannelTags.DISCUSSION),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.groups_channel_discussion),
                                style = AetherTheme.typography.bodyEmphasis,
                                color = AetherTheme.colors.ink,
                            )
                            Text(
                                stringResource(R.string.groups_channel_discussion_hint),
                                style = AetherTheme.typography.bodySmall,
                                color = AetherTheme.colors.inkSecondary,
                            )
                        }
                        Switch(checked = state.withDiscussion, onCheckedChange = null)
                    }
                }
            }
            item(key = "create") {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    PrimaryPillButton(
                        stringResource(R.string.groups_community_create),
                        onClick = actions::onCreate,
                        enabled = state.canCreate,
                        busy = state.working,
                        modifier = Modifier.testTag(ChannelTags.CREATE),
                    )
                }
            }
        }
    }
}

object ChannelTags {
    const val LIST = "channel_list"
    const val SHARE = "channel_share"
    const val SUBSCRIBE = "channel_subscribe"
    const val UNSUBSCRIBE = "channel_unsubscribe"
    const val DRAFT = "channel_draft"
    const val PUBLISH = "channel_publish"
    const val ATTACH = "channel_attach"
    const val NAME = "channel_name"
    const val HANDLE = "channel_handle"
    const val DISCUSSION = "channel_discussion"
    const val CREATE = "channel_create"

    fun post(id: String) = "channel_post_$id"

    fun react(id: String) = "channel_react_$id"

    fun comments(id: String) = "channel_comments_$id"
}

private const val QUICK_REACTION = "\uD83D\uDC4D"
private const val SKELETON_ROWS = 5

private fun Long.toPluralQuantity(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
