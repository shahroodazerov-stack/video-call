package com.aether.feature.groups.create

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddAPhoto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.GroupLimits
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import com.aether.feature.groups.common.groupsFieldColors
import kotlinx.collections.immutable.ImmutableList

private val ContactCardShape = RoundedCornerShape(20.dp)

/** Callbacks of the stateless create-group screen (kept in one object so tests can record them). */
interface CreateGroupActions {
    fun onBack()
    fun onQueryChange(query: String)
    fun onToggle(contact: ContactUi)
    fun onNext()
    fun onNameChange(name: String)
    fun onDescriptionChange(text: String)
    fun onPickIcon()
    fun onRemoveIcon()
    fun onCreate()
}

object CreateGroupTags {
    const val SEARCH = "create_group_search"
    const val NEXT = "create_group_next"
    const val NAME = "create_group_name"
    const val DESCRIPTION = "create_group_description"
    const val CREATE = "create_group_create"
    const val ICON = "create_group_icon"
    fun contact(id: String) = "create_group_contact_$id"
}

@Composable
fun CreateGroupRoute(onBack: () -> Unit, onCreated: (groupId: String) -> Unit, viewModel: CreateGroupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(viewModel::onIconPicked) }
    LaunchedEffect(state.createdGroupId) { state.createdGroupId?.let(onCreated) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onErrorShown()
        }
    }
    BackHandler(enabled = state.step == CreateGroupStep.Details) { viewModel.onBackToMembers() }
    val actions = remember(viewModel) {
        object : CreateGroupActions {
            override fun onBack() = if (viewModel.state.value.step == CreateGroupStep.Details) viewModel.onBackToMembers() else onBack()
            override fun onQueryChange(query: String) = viewModel.onQueryChange(query)
            override fun onToggle(contact: ContactUi) = viewModel.onToggle(contact)
            override fun onNext() = viewModel.onNext()
            override fun onNameChange(name: String) = viewModel.onNameChange(name)
            override fun onDescriptionChange(text: String) = viewModel.onDescriptionChange(text)
            override fun onPickIcon() = picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            override fun onRemoveIcon() = viewModel.onRemoveIcon()
            override fun onCreate() = viewModel.onCreate()
        }
    }
    CreateGroupScreen(state, actions, snackbar)
}

@Composable
fun CreateGroupScreen(
    state: CreateGroupUiState,
    actions: CreateGroupActions,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
) {
    val reducedMotion = AetherTheme.motion.reducedMotion
    AetherScaffold(
        topBar = {
            GroupsTopBar(
                title = stringResource(
                    if (state.step == CreateGroupStep.Members) R.string.groups_create_add_members else R.string.groups_create_title,
                ),
                subtitle = pluralStringResource(
                    R.plurals.groups_selected_count,
                    state.selected.size,
                    state.selected.size,
                    GroupLimits.MAX_MEMBERS,
                ),
                onBack = actions::onBack,
            )
        },
        bottomBar = {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                if (state.step == CreateGroupStep.Members) {
                    PrimaryPillButton(
                        text = stringResource(R.string.groups_next),
                        onClick = actions::onNext,
                        enabled = state.canContinue,
                        modifier = Modifier.fillMaxWidth().testTag(CreateGroupTags.NEXT),
                    )
                } else {
                    PrimaryPillButton(
                        text = stringResource(R.string.groups_create_action),
                        onClick = actions::onCreate,
                        enabled = state.canCreate,
                        busy = state.creating,
                        modifier = Modifier.fillMaxWidth().testTag(CreateGroupTags.CREATE),
                    )
                }
            }
        },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        AnimatedContent(
            targetState = state.step,
            transitionSpec = {
                if (reducedMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val forward = targetState == CreateGroupStep.Details
                    (slideInHorizontally { if (forward) it / 3 else -it / 3 } + fadeIn()) togetherWith
                        (slideOutHorizontally { if (forward) -it / 3 else it / 3 } + fadeOut())
                }
            },
            label = "createGroupStep",
        ) { step ->
            when (step) {
                CreateGroupStep.Members -> MembersStep(state, actions, padding)
                CreateGroupStep.Details -> DetailsStep(state, actions, padding)
            }
        }
    }
}

@Composable
private fun MembersStep(state: CreateGroupUiState, actions: CreateGroupActions, padding: PaddingValues) =
    ContactPicker(state.query, state.contacts, state.selected, actions::onQueryChange, actions::onToggle, padding)

/** Contacts with a search field and the chosen ones on top; [lead] goes above all of it. */
@Composable
internal fun ContactPicker(
    query: String,
    contacts: ImmutableList<ContactUi>,
    selected: ImmutableList<ContactUi>,
    onQueryChange: (String) -> Unit,
    onToggle: (ContactUi) -> Unit,
    padding: PaddingValues,
    lead: LazyListScope.() -> Unit = {},
) {
    val colors = AetherTheme.colors
    val selectedIds = remember(selected) { selected.mapTo(HashSet()) { it.userId } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        lead()
        item(key = "search") {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                placeholder = { Text(stringResource(R.string.groups_search_contacts)) },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                colors = groupsFieldColors(),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(CreateGroupTags.SEARCH),
            )
        }
        if (selected.isNotEmpty()) {
            item(key = "selected") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    items(selected, key = { it.userId }) { contact ->
                        SelectedChip(
                            contact,
                            onRemove = { onToggle(contact) },
                        )
                    }
                }
            }
        }
        item(key = "header") { SectionHeader(stringResource(R.string.groups_contacts)) }
        if (contacts.isEmpty()) {
            item(key = "empty") {
                Text(
                    stringResource(R.string.groups_no_contacts),
                    style = AetherTheme.typography.body,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(24.dp),
                )
            }
        }
        items(contacts, key = { it.userId }) { contact ->
            ContactRow(contact, selected = contact.userId in selectedIds, onClick = { onToggle(contact) })
        }
    }
}

@Composable
private fun SelectedChip(contact: ContactUi, onRemove: () -> Unit) {
    val colors = AetherTheme.colors
    val remove = stringResource(R.string.groups_remove_selection, contact.name)
    Column(
        Modifier
            .width(64.dp)
            .aetherTactilePress(causticColor = colors.specularHighlight)
            .clickable(role = Role.Button, onClickLabel = remove, onClick = onRemove),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            AetherAvatar(AvatarUiModel(contact.userId, contact.name, contact.avatarPath), size = 52.dp)
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceElevated)
                    .border(0.75.dp, colors.specularHighlight.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = remove, tint = colors.ink, modifier = Modifier.size(12.dp))
            }
        }
        Text(contact.name, style = AetherTheme.typography.caption, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ContactRow(contact: ContactUi, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .aetherTactilePress(causticColor = if (selected) colors.causticGlow else colors.specularHighlight),
        shape = ContactCardShape,
        elevated = selected,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .semantics { this.selected = selected }
                .clickable(role = Role.Checkbox, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag(CreateGroupTags.contact(contact.userId)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherAvatar(AvatarUiModel(contact.userId, contact.name, contact.avatarPath), size = 46.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    contact.name,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                contact.username?.let { Text("@$it", style = AetherTheme.typography.bodySmall, color = colors.inkSecondary, maxLines = 1) }
            }
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .then(
                        if (selected) {
                            Modifier
                                .background(colors.outgoingBubbleEnd)
                                .border(0.75.dp, colors.specularHighlight.copy(alpha = 0.5f), CircleShape)
                        } else {
                            Modifier.border(1.5.dp, colors.inkTertiary, CircleShape)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.onOutgoingBubble, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun DetailsStep(state: CreateGroupUiState, actions: CreateGroupActions, padding: PaddingValues) {
    val colors = AetherTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "icon") {
            Spacer(Modifier.height(16.dp))
            IconPicker(state, actions)
        }
        item(key = "fields") {
            GroupsCard(Modifier.padding(vertical = 12.dp)) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GroupsTextField(
                        value = state.name,
                        onValueChange = actions::onNameChange,
                        label = stringResource(R.string.groups_name),
                        supporting = "${state.name.length} / ${GroupLimits.MAX_NAME_LENGTH}",
                        fieldTag = CreateGroupTags.NAME,
                    )
                    GroupsTextField(
                        value = state.description,
                        onValueChange = actions::onDescriptionChange,
                        label = stringResource(R.string.groups_description_optional),
                        singleLine = false,
                        minLines = 2,
                        maxLines = 5,
                        fieldTag = CreateGroupTags.DESCRIPTION,
                    )
                    Text(stringResource(R.string.groups_e2ee_note), style = AetherTheme.typography.caption, color = colors.inkTertiary)
                }
            }
        }
        item(key = "members") {
            SectionHeader(pluralStringResource(R.plurals.groups_member_count, state.selected.size + 1, state.selected.size + 1))
        }
        items(state.selected, key = { it.userId }) { contact ->
            ContactRow(
                contact,
                selected = true,
                onClick = { actions.onToggle(contact) },
            )
        }
    }
}

@Composable
private fun IconPicker(state: CreateGroupUiState, actions: CreateGroupActions) {
    val colors = AetherTheme.colors
    val label = stringResource(R.string.groups_pick_icon)
    Box(contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(112.dp)
                .aetherTactilePress(causticColor = colors.causticGlow)
                .clip(CircleShape)
                .background(colors.outgoingBubbleBrush, alpha = 0.22f)
                .border(1.25.dp, colors.specularHighlight.copy(alpha = 0.45f), CircleShape)
                .clickable(role = Role.Button, onClickLabel = label, onClick = actions::onPickIcon)
                .testTag(CreateGroupTags.ICON),
            contentAlignment = Alignment.Center,
        ) {
            val icon = state.icon
            when {
                state.processingIcon -> CircularProgressIndicator(color = colors.accent)
                icon != null -> Image(icon, contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else -> Icon(Icons.Rounded.AddAPhoto, contentDescription = label, tint = colors.accent, modifier = Modifier.size(36.dp))
            }
        }
        if (state.icon != null) {
            val remove = stringResource(R.string.groups_remove_icon)
            AetherOrbButton(
                onClick = actions::onRemoveIcon,
                contentDescription = remove,
                size = 32.dp,
                style = OrbStyle.SmokedGlass,
                modifier = Modifier.align(Alignment.TopEnd),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}
