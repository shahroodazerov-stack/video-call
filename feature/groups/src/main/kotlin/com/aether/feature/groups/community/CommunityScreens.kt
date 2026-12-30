package com.aether.feature.groups.community

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material3.Checkbox
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.NewCommunity
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import com.aether.feature.groups.info.AddMembersSheet
import com.aether.feature.groups.info.LeaveDialog

@Composable
fun CommunityRoute(onBack: () -> Unit, onOpenChat: (String) -> Unit, viewModel: CommunityViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    LaunchedEffect(state.left) { if (state.left) onBack() }
    CommunityScreen(state, viewModel, onBack, onOpenChat, snackbar)
}

/** Phase 113 — community home: the read-only announcement feed and the topic groups. */
@Composable
fun CommunityScreen(
    state: CommunityUiState,
    actions: CommunityActions,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    snackbar: SnackbarHostState,
) {
    var adding by rememberSaveable { mutableStateOf(false) }
    var inviting by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    if (leaving) {
        LeaveDialog(state.name, onDismiss = { leaving = false }) {
            leaving = false
            actions.onLeave()
        }
    }
    AetherScaffold(
        topBar = { GroupsTopBar(title = state.name, subtitle = state.description, onBack = onBack) },
        overlay = {
            SnackbarHost(snackbar)
            AddMembersSheet(inviting, state.candidates, onDismiss = { inviting = false }) {
                inviting = false
                actions.onAddMembers(it)
            }
        },
    ) { padding ->
        if (state.loading) {
            Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            return@AetherScaffold
        }
        LazyColumn(Modifier.fillMaxSize().testTag(CommunityTags.LIST), contentPadding = padding) {
            state.announcement?.let { feed ->
                item(key = "announcements") {
                    SectionHeader(stringResource(R.string.groups_community_announcements))
                    GroupsCard {
                        GroupsRow(
                            feed.name,
                            subtitle = stringResource(R.string.groups_community_announcements_hint),
                            icon = Icons.Rounded.Campaign,
                            tint = AetherTheme.colors.alert,
                            onClick = { onOpenChat(feed.groupId) },
                            modifier = Modifier.testTag(CommunityTags.topic(feed.groupId)),
                        )
                    }
                }
            }
            item(key = "topics-header") { SectionHeader(stringResource(R.string.groups_community_topics)) }
            items(state.topics, key = { it.groupId }) { topic ->
                GroupsCard(Modifier.padding(vertical = 4.dp)) {
                    GroupsRow(
                        topic.name,
                        subtitle = pluralStringResource(R.plurals.groups_member_count, topic.memberCount, topic.memberCount),
                        icon = Icons.Rounded.Tag,
                        onClick = { onOpenChat(topic.groupId) },
                        modifier = Modifier.testTag(CommunityTags.topic(topic.groupId)),
                    )
                }
            }
            if (state.isAdmin) {
                item(key = "add") {
                    GroupsCard(Modifier.padding(top = 12.dp)) {
                        GroupsRow(
                            stringResource(R.string.groups_community_add_topic),
                            icon = Icons.Rounded.Add,
                            onClick = { adding = !adding },
                            modifier = Modifier.testTag(CommunityTags.ADD_TOPIC),
                        )
                        if (adding) {
                            AddTopicForm(onAdd = { name ->
                                adding = false
                                actions.onAddTopic(name)
                            })
                        }
                        GroupsRow(
                            stringResource(R.string.groups_create_add_members),
                            icon = Icons.Rounded.PersonAdd,
                            onClick = { inviting = true },
                            modifier = Modifier.testTag(CommunityTags.ADD_MEMBERS),
                        )
                    }
                }
            }
            item(key = "leave") {
                GroupsCard(Modifier.padding(top = 12.dp, bottom = 16.dp)) {
                    GroupsRow(
                        stringResource(R.string.groups_community_leave),
                        icon = Icons.AutoMirrored.Rounded.Logout,
                        destructive = true,
                        onClick = { leaving = true },
                        modifier = Modifier.testTag(CommunityTags.LEAVE),
                    )
                }
            }
        }
    }
}

@Composable
private fun AddTopicForm(onAdd: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GroupsTextField(name, { name = it }, stringResource(R.string.groups_community_topic_name), fieldTag = CommunityTags.TOPIC_FIELD)
        AetherCrystalButton(
            text = stringResource(R.string.groups_community_create),
            onClick = { onAdd(name) },
            enabled = name.isNotBlank(),
            modifier = Modifier.align(Alignment.End).testTag(CommunityTags.TOPIC_CREATE),
        )
    }
}

@Composable
fun CreateCommunityRoute(onBack: () -> Unit, onCreated: (String) -> Unit, viewModel: CreateCommunityViewModel = hiltViewModel()) {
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
    CreateCommunityScreen(state, viewModel, onBack, snackbar)
}

/** Phase 113 — name, description, starter topics and members of a new community. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateCommunityScreen(
    state: CreateCommunityUiState,
    actions: CreateCommunityActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_community_new), onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().testTag(CommunityTags.CREATE_LIST), contentPadding = padding) {
            item(key = "fields") {
                GroupsCard(Modifier.padding(vertical = 8.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        GroupsTextField(
                            state.name,
                            actions::onName,
                            stringResource(R.string.groups_community_name),
                            fieldTag = CommunityTags.NAME,
                        )
                        GroupsTextField(
                            state.description,
                            actions::onDescription,
                            stringResource(R.string.groups_community_description),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4,
                        )
                    }
                }
            }
            item(key = "topics") {
                SectionHeader(stringResource(R.string.groups_community_starter_topics))
                FlowRow(
                    Modifier.padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NewCommunity.DEFAULT_TOPICS.forEach { topic ->
                        TopicChip(topic, selected = topic in state.topics, onToggle = { actions.onToggleTopic(topic) })
                    }
                }
            }
            item(key = "members") { SectionHeader(stringResource(R.string.groups_community_members)) }
            items(state.contacts, key = { it.userId }) { contact ->
                val checked = contact.userId in state.selected
                GroupsCard(Modifier.padding(vertical = 3.dp)) {
                    GroupsRow(
                        contact.name,
                        subtitle = contact.username?.let { "@$it" },
                        tactile = true,
                        modifier = Modifier
                            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { actions.onToggleMember(contact.userId) })
                            .testTag(CommunityTags.member(contact.userId)),
                    ) { Checkbox(checked = checked, onCheckedChange = null) }
                }
            }
            item(key = "create") {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    PrimaryPillButton(
                        stringResource(R.string.groups_community_create),
                        onClick = actions::onCreate,
                        enabled = state.canCreate,
                        busy = state.working,
                        modifier = Modifier.fillMaxWidth().testTag(CommunityTags.CREATE),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopicChip(label: String, selected: Boolean, onToggle: () -> Unit) {
    val colors = AetherTheme.colors
    val shape = RoundedCornerShape(20.dp)
    val borderColor = if (selected) colors.specularHighlight.copy(alpha = 0.55f) else colors.hairline
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .aetherTactilePress(causticColor = if (selected) colors.causticGlow else colors.specularHighlight)
            .clip(shape)
            .background(if (selected) colors.outgoingBubbleEnd else colors.surfaceElevated)
            .border(0.75.dp, borderColor, shape)
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(CommunityTags.topicChip(label)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "# $label",
            style = AetherTheme.typography.label,
            color = if (selected) colors.onOutgoingBubble else colors.ink,
        )
    }
}

object CommunityTags {
    const val LIST = "community_list"
    const val CREATE_LIST = "community_create_list"
    const val ADD_TOPIC = "community_add_topic"
    const val ADD_MEMBERS = "community_add_members"
    const val LEAVE = "community_leave"
    const val TOPIC_FIELD = "community_topic_field"
    const val TOPIC_CREATE = "community_topic_create"
    const val NAME = "community_name"
    const val CREATE = "community_create"

    fun topic(groupId: String) = "community_topic_$groupId"

    fun topicChip(name: String) = "community_chip_$name"

    fun member(userId: String) = "community_member_$userId"
}

private const val SKELETON_ROWS = 5
