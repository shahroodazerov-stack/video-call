package com.aether.feature.groups.channel

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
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
        listOfNotNull(state.handle?.let(::handleOf), count).joinToString(" · ")
    } else {
        null
    }
    if (!state.loading && !state.known) {
        NotSubscribed(state, actions, onBack, snackbar)
        return
    }
    AetherPage(
        title = state.name,
        subtitle = subtitle,
        onBack = onBack,
        listModifier = Modifier.testTag(ChannelTags.LIST),
        spacing = 6.dp,
        actions = {
            state.link?.let { link ->
                AetherPebble(
                    onClick = { onShare(link) },
                    contentDescription = stringResource(R.string.groups_channel_share),
                    modifier = Modifier.testTag(ChannelTags.SHARE),
                ) { Icon(AetherIcon.Share.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
            }
        },
        bottomBar = { if (state.isOwner) OwnerComposer(state, actions) },
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        if (state.loading) return@AetherPage loadingRows()
        item(key = "header") { Header(state, actions) }
        if (state.posts.isEmpty()) {
            item(key = "empty") { EmptyState(AetherIcon.Megaphone.image, stringResource(R.string.groups_channel_empty)) }
        }
        items(state.posts, key = { it.id }) { post ->
            Post(post, interactive = state.subscribed || state.isOwner, actions, Modifier.animateItem())
        }
    }
}

@Composable
private fun Header(state: ChannelUiState, actions: ChannelActions) {
    Column(Modifier.fillMaxWidth()) {
        state.description?.let {
            Text(
                it,
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.ink,
                modifier = Modifier.padding(horizontal = PageMargin),
            )
        }
        PageNote(stringResource(R.string.groups_channel_privacy))
        if (state.subscribed && !state.isOwner) {
            AetherTextButton(
                onClick = actions::onUnsubscribe,
                modifier = Modifier.padding(horizontal = PageMargin).testTag(ChannelTags.UNSUBSCRIBE),
                role = TextButtonRole.Danger,
            ) { Text(stringResource(R.string.groups_channel_unsubscribe)) }
        }
    }
}

@Composable
private fun NotSubscribed(state: ChannelUiState, actions: ChannelActions, onBack: () -> Unit, snackbar: SnackbarHostState) {
    AetherScaffold(
        topBar = { AetherHeader(state.name, onBack = onBack) },
        overlay = { AetherSnackbarHost(snackbar) },
    ) { padding ->
        val text = when {
            state.pending -> R.string.groups_channel_pending
            state.canSubscribe -> R.string.groups_channel_privacy
            else -> R.string.groups_channel_unknown
        }
        Doorway(AetherIcon.Megaphone, stringResource(text), Modifier.padding(padding)) {
            if (!state.canSubscribe || state.pending) return@Doorway
            PageButton(
                stringResource(R.string.groups_channel_subscribe),
                onClick = actions::onSubscribe,
                busy = state.working,
                modifier = Modifier.testTag(ChannelTags.SUBSCRIBE),
            )
        }
    }
}

/** One thing the channel said. The reactions hang from its lower edge as bubbles that can be pressed. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Post(post: ChannelPostUi, interactive: Boolean, actions: ChannelActions, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        AetherTray(
            modifier = Modifier.fillMaxWidth().testTag(ChannelTags.post(post.id)),
            shape = MatterShape.Tray,
            matter = AetherTheme.matter.theirs,
            onClick = { actions.onOpenChat(post.id) },
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 26.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (post.body.isNotEmpty()) Text(post.body, style = AetherTheme.typography.body, color = colors.onIncomingBubble)
                if (post.hasMore) {
                    Text(
                        stringResource(R.string.groups_channel_open_post),
                        style = AetherTheme.typography.label,
                        color = colors.onIncomingBubble,
                    )
                }
                val views = NumberFormat.getIntegerInstance().format(post.views)
                Text(
                    pluralStringResource(R.plurals.groups_channel_views, post.views, views) + " · " + post.time,
                    style = AetherTheme.typography.labelSmall,
                    color = colors.onIncomingBubbleSecondary,
                )
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().offset(y = -HANG).padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            post.reactions.forEach { chip ->
                AetherChip(
                    label = "${chip.emoji} ${chip.count}",
                    selected = false,
                    enabled = interactive,
                    role = Role.Button,
                    onClick = { actions.onReact(post.id, chip.emoji) },
                )
            }
            if (interactive) {
                AetherChip(
                    label = "+ $QUICK_REACTION",
                    selected = false,
                    role = Role.Button,
                    onClick = { actions.onReact(post.id, QUICK_REACTION) },
                    modifier = Modifier.testTag(ChannelTags.react(post.id)),
                )
            }
            if (post.hasComments) {
                AetherChip(
                    label = stringResource(R.string.groups_channel_comments),
                    selected = false,
                    role = Role.Button,
                    icon = AetherIcon.Chats.image,
                    onClick = { actions.onComments(post.id) },
                    modifier = Modifier.testTag(ChannelTags.comments(post.id)),
                )
            }
        }
    }
}

@Composable
private fun OwnerComposer(state: ChannelUiState, actions: ChannelActions) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AetherPebble(
            onClick = { actions.onOpenChat(null) },
            contentDescription = stringResource(R.string.groups_channel_post_media),
            modifier = Modifier.testTag(ChannelTags.ATTACH),
        ) { Icon(AetherIcon.Attach.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
        AetherTextField(
            state.draft,
            actions::onDraft,
            placeholder = stringResource(R.string.groups_channel_draft),
            modifier = Modifier.weight(1f).testTag(ChannelTags.DRAFT),
            singleLine = false,
            maxLines = 5,
        )
        AetherPebble(
            onClick = actions::onPublish,
            contentDescription = stringResource(R.string.groups_channel_publish),
            style = PebbleStyle.Mine,
            enabled = state.draft.isNotBlank() && !state.working,
            modifier = Modifier.testTag(ChannelTags.PUBLISH),
        ) { Icon(AetherIcon.Send.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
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
    AetherPage(
        title = stringResource(R.string.groups_channel_new),
        onBack = onBack,
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        item(key = "fields") {
            Column(
                Modifier.padding(horizontal = PageMargin, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                AetherTextField(
                    state.name,
                    actions::onName,
                    label = stringResource(R.string.groups_channel_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag(ChannelTags.NAME),
                )
                AetherTextField(
                    state.description,
                    actions::onDescription,
                    label = stringResource(R.string.groups_channel_description),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                AetherTextField(
                    state.handle,
                    actions::onHandle,
                    label = stringResource(R.string.groups_channel_handle),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag(ChannelTags.HANDLE),
                )
            }
        }
        item(key = "discussion") {
            SwitchRow(
                title = stringResource(R.string.groups_channel_discussion),
                subtitle = stringResource(R.string.groups_channel_discussion_hint),
                icon = AetherIcon.Chats.image,
                checked = state.withDiscussion,
                onChange = actions::onDiscussion,
                modifier = Modifier.testTag(ChannelTags.DISCUSSION),
            )
        }
        item(key = "create") {
            PageButton(
                stringResource(R.string.groups_community_create),
                onClick = actions::onCreate,
                enabled = state.canCreate,
                busy = state.working,
                modifier = Modifier.testTag(ChannelTags.CREATE),
            )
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

/** How far the reactions reach up over the lower edge of a post. */
private val HANG = 16.dp

private fun Long.toPluralQuantity(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
