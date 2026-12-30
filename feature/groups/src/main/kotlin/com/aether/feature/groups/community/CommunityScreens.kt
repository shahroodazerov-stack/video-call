package com.aether.feature.groups.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.sync.groups.NewCommunity
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageMargin
import com.aether.feature.groups.common.PersonRow
import com.aether.feature.groups.common.loadingRows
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
    AetherPage(
        title = state.name,
        subtitle = state.description,
        onBack = onBack,
        listModifier = Modifier.testTag(CommunityTags.LIST),
        overlay = {
            AetherSnackbarHost(snackbar)
            AddMembersSheet(inviting, state.candidates, onDismiss = { inviting = false }) {
                inviting = false
                actions.onAddMembers(it)
            }
        },
    ) {
        if (state.loading) return@AetherPage loadingRows()
        state.announcement?.let { feed ->
            item(key = "announcements") {
                AetherTray(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp).testTag(CommunityTags.topic(feed.groupId)),
                    onClick = { onOpenChat(feed.groupId) },
                ) {
                    GroupsRow(
                        stringResource(R.string.groups_community_announcements),
                        subtitle = stringResource(R.string.groups_community_announcements_hint),
                        icon = AetherIcon.Megaphone.image,
                    )
                }
            }
        }
        item(key = "topics-header") { SectionTitle(stringResource(R.string.groups_community_topics)) }
        items(state.topics, key = { it.groupId }) { topic ->
            GroupsRow(
                topic.name,
                subtitle = pluralStringResource(R.plurals.groups_member_count, topic.memberCount, topic.memberCount),
                icon = AetherIcon.Hash.image,
                onClick = { onOpenChat(topic.groupId) },
                modifier = Modifier.animateItem().testTag(CommunityTags.topic(topic.groupId)),
            )
        }
        if (state.isAdmin) {
            item(key = "add") {
                Column {
                    GroupsRow(
                        stringResource(R.string.groups_community_add_topic),
                        icon = AetherIcon.Add.image,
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
                        icon = AetherIcon.PersonAdd.image,
                        onClick = { inviting = true },
                        modifier = Modifier.testTag(CommunityTags.ADD_MEMBERS),
                    )
                }
            }
        }
        item(key = "leave") {
            GroupsRow(
                stringResource(R.string.groups_community_leave),
                icon = AetherIcon.Exit.image,
                danger = true,
                onClick = { leaving = true },
                modifier = Modifier.padding(top = 24.dp).testTag(CommunityTags.LEAVE),
            )
        }
    }
}

@Composable
private fun AddTopicForm(onAdd: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val create = { if (name.isNotBlank()) onAdd(name) }
    AetherTextField(
        name,
        { name = it },
        placeholder = stringResource(R.string.groups_community_topic_name),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { create() }),
        trailing = {
            AetherPebble(
                onClick = create,
                contentDescription = stringResource(R.string.groups_community_create),
                size = 44.dp,
                style = PebbleStyle.Mine,
                enabled = name.isNotBlank(),
                modifier = Modifier.testTag(CommunityTags.TOPIC_CREATE),
            ) { Icon(AetherIcon.Check.image, contentDescription = null, modifier = Modifier.size(20.dp)) }
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp).testTag(CommunityTags.TOPIC_FIELD),
    )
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
    AetherPage(
        title = stringResource(R.string.groups_community_new),
        onBack = onBack,
        listModifier = Modifier.testTag(CommunityTags.CREATE_LIST),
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
                    label = stringResource(R.string.groups_community_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag(CommunityTags.NAME),
                )
                AetherTextField(
                    state.description,
                    actions::onDescription,
                    label = stringResource(R.string.groups_community_description),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item(key = "topics") {
            Column {
                SectionTitle(stringResource(R.string.groups_community_starter_topics))
                FlowRow(
                    Modifier.padding(horizontal = PageMargin, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NewCommunity.DEFAULT_TOPICS.forEach { topic ->
                        AetherChip(
                            label = topic,
                            icon = AetherIcon.Hash.image,
                            selected = topic in state.topics,
                            role = Role.Checkbox,
                            onClick = { actions.onToggleTopic(topic) },
                            modifier = Modifier.testTag(CommunityTags.topicChip(topic)),
                        )
                    }
                }
            }
        }
        item(key = "members") { SectionTitle(stringResource(R.string.groups_community_members)) }
        items(state.contacts, key = { it.userId }) { contact ->
            PersonRow(
                id = contact.userId,
                name = contact.name,
                username = contact.username,
                avatarPath = contact.avatarPath,
                checked = contact.userId in state.selected,
                onClick = { actions.onToggleMember(contact.userId) },
                modifier = Modifier.testTag(CommunityTags.member(contact.userId)),
            )
        }
        item(key = "create") {
            PageButton(
                stringResource(R.string.groups_community_create),
                onClick = actions::onCreate,
                enabled = state.canCreate,
                busy = state.working,
                modifier = Modifier.testTag(CommunityTags.CREATE),
            )
        }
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
