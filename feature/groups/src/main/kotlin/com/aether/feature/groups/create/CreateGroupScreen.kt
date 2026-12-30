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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.GroupLimits
import com.aether.feature.groups.R
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageMargin
import com.aether.feature.groups.common.PageNote
import com.aether.feature.groups.common.PersonRow
import kotlinx.collections.immutable.ImmutableList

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
            AetherHeader(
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
            if (state.step == CreateGroupStep.Members) {
                PageButton(
                    text = stringResource(R.string.groups_next),
                    onClick = actions::onNext,
                    enabled = state.canContinue,
                    modifier = Modifier.testTag(CreateGroupTags.NEXT),
                )
            } else {
                PageButton(
                    text = stringResource(R.string.groups_create_action),
                    onClick = actions::onCreate,
                    enabled = state.canCreate,
                    busy = state.creating,
                    modifier = Modifier.testTag(CreateGroupTags.CREATE),
                )
            }
        },
        overlay = { AetherSnackbarHost(snackbar) },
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
    val selectedIds = remember(selected) { selected.mapTo(HashSet()) { it.userId } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        lead()
        item(key = "search") {
            AetherTextField(
                value = query,
                onValueChange = onQueryChange,
                leading = { Icon(AetherIcon.Search.image, contentDescription = null, tint = AetherTheme.colors.inkSecondary) },
                placeholder = stringResource(R.string.groups_search_contacts),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp).testTag(CreateGroupTags.SEARCH),
            )
        }
        if (selected.isNotEmpty()) {
            item(key = "selected") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PageMargin),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    items(selected, key = { it.userId }) { contact ->
                        ChosenPerson(contact, onRemove = { onToggle(contact) }, modifier = Modifier.animateItem())
                    }
                }
            }
        }
        item(key = "header") { SectionTitle(stringResource(R.string.groups_contacts)) }
        if (contacts.isEmpty()) {
            item(key = "empty") {
                PageNote(stringResource(R.string.groups_no_contacts))
            }
        }
        items(contacts, key = { it.userId }) { contact ->
            ContactRow(contact, selected = contact.userId in selectedIds, onClick = { onToggle(contact) })
        }
    }
}

/** Someone already chosen, as a bubble with their name under it; pressing it lets them go again. */
@Composable
private fun ChosenPerson(contact: ContactUi, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val remove = stringResource(R.string.groups_remove_selection, contact.name)
    val press = rememberPress()
    Column(
        modifier
            .width(72.dp)
            .riseIn()
            .squish(press, give = Give.Soft)
            .clickable(
                remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = remove,
                onClick = onRemove,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            AetherAvatar(
                AvatarUiModel(contact.userId, contact.name, contact.avatarPath),
                size = 60.dp,
                press = press,
                contentDescription = null,
            )
            Box(
                Modifier.align(Alignment.TopEnd).size(22.dp).matter(AetherTheme.matter.raised, MatterShape.Bead),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AetherIcon.Close.image, contentDescription = null, tint = colors.ink, modifier = Modifier.size(12.dp))
            }
        }
        Text(contact.name, style = AetherTheme.typography.labelSmall, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ContactRow(contact: ContactUi, selected: Boolean, onClick: () -> Unit) {
    PersonRow(
        id = contact.userId,
        name = contact.name,
        username = contact.username,
        avatarPath = contact.avatarPath,
        checked = selected,
        onClick = onClick,
        modifier = Modifier.testTag(CreateGroupTags.contact(contact.userId)),
    )
}

@Composable
private fun DetailsStep(state: CreateGroupUiState, actions: CreateGroupActions, padding: PaddingValues) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "icon") { IconPicker(state, actions) }
        item(key = "fields") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                AetherTextField(
                    value = state.name,
                    onValueChange = actions::onNameChange,
                    label = stringResource(R.string.groups_name),
                    supporting = stringResource(R.string.groups_length, state.name.length, GroupLimits.MAX_NAME_LENGTH),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag(CreateGroupTags.NAME),
                )
                AetherTextField(
                    value = state.description,
                    onValueChange = actions::onDescriptionChange,
                    label = stringResource(R.string.groups_description_optional),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag(CreateGroupTags.DESCRIPTION),
                )
            }
            PageNote(stringResource(R.string.groups_e2ee_note))
        }
        item(key = "members") {
            SectionTitle(pluralStringResource(R.plurals.groups_member_count, state.selected.size + 1, state.selected.size + 1))
        }
        items(state.selected, key = { it.userId }) { contact ->
            ContactRow(contact, selected = true, onClick = { actions.onToggle(contact) })
        }
    }
}

/** The bubble the group is going to live in. A press puts a picture inside it. */
@Composable
private fun IconPicker(state: CreateGroupUiState, actions: CreateGroupActions) {
    val label = stringResource(R.string.groups_pick_icon)
    val press = rememberPress()
    Box(Modifier.padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
        BubbleSatellites(around = ICON)
        Box(
            Modifier
                .size(ICON)
                .squish(press, give = Give.Soft)
                .soapBubble(filled = state.icon != null, flowing = true, seed = 4.4f, press = press)
                .clickable(
                    remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClickLabel = label,
                    onClick = actions::onPickIcon,
                )
                .testTag(CreateGroupTags.ICON),
            contentAlignment = Alignment.Center,
        ) {
            val icon = state.icon
            when {
                state.processingIcon -> BubbleLoader()
                icon != null -> Image(
                    icon,
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
                else -> Icon(
                    AetherIcon.Camera.image,
                    contentDescription = label,
                    tint = AetherTheme.colors.ink,
                    modifier = Modifier.size(38.dp),
                )
            }
        }
        if (state.icon != null) {
            AetherPebble(
                onClick = actions::onRemoveIcon,
                contentDescription = stringResource(R.string.groups_remove_icon),
                size = 44.dp,
                modifier = Modifier.align(Alignment.TopEnd),
            ) {
                Icon(AetherIcon.Close.image, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

private val ICON = 148.dp
