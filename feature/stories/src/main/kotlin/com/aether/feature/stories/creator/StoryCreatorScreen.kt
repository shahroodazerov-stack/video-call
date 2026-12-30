package com.aether.feature.stories.creator

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.OverlayPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.sheet.AetherSheet
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.feature.stories.R
import com.aether.feature.stories.common.CARD_MARGIN
import com.aether.feature.stories.common.CardInk
import com.aether.feature.stories.common.StoryBackdrop
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.common.fittedStyle
import com.aether.feature.stories.common.textStyle
import kotlin.math.max

object StoryCreatorTestTags {
    const val ROOT = "studio"
    const val CLOSE = "studio-close"
    const val TEXT_FIELD = "studio-text"
    const val CAPTION_FIELD = "studio-caption"
    const val PICK_PHOTO = "studio-pick-photo"
    const val TAKE_PHOTO = "studio-take-photo"
    const val EDIT_PHOTO = "studio-edit-photo"
    const val REMOVE_PHOTO = "studio-remove-photo"
    const val PHOTO = "studio-photo"
    const val AUDIENCE = "studio-audience"
    const val AUDIENCE_SHEET = "studio-audience-sheet"
    const val AUDIENCE_DONE = "studio-audience-done"
    const val LIST_EDITOR = "studio-list-editor"
    const val LIST_SAVE = "studio-list-save"
    const val POST = "studio-post"
    const val ERROR = "studio-error"
    const val BUSY = "studio-busy"
    fun mode(mode: CreatorMode) = "studio-mode-${mode.name}"
    fun font(font: StoryFont) = "studio-font-${font.key}"
    fun gradient(gradient: StoryGradient) = "studio-gradient-${gradient.name}"
    fun audience(audience: StoryAudience) = "studio-audience-${audience.name}"
    fun editList(type: AudienceListType) = "studio-edit-list-${type.name}"
    fun member(userId: String) = "studio-member-$userId"
}

/** The creator studio; pickers, the camera and the overlay editor are launched by [StoryCreatorRoute]. */
@Composable
fun StoryCreatorScreen(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier = Modifier) {
    DarkStudio {
        Box(modifier.fillMaxSize().background(Color.Black).testTag(StoryCreatorTestTags.ROOT)) {
            when (state.mode) {
                CreatorMode.Text -> TextCanvas(state, actions)
                CreatorMode.Photo -> PhotoCanvas(state, actions)
            }
            TopBar(state, actions, Modifier.align(Alignment.TopCenter))
            BottomBar(state, actions, Modifier.align(Alignment.BottomCenter))
            if (state.preparing || state.posting) Busy(posting = state.posting)
            state.error?.let { error ->
                AetherTray(
                    onClick = actions.onDismissError,
                    shape = MatterShape.Field,
                    matter = AetherTheme.matter.raised,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 80.dp, start = 20.dp, end = 20.dp)
                        .testTag(StoryCreatorTestTags.ERROR),
                ) {
                    Text(
                        text = stringResource(error),
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.ink,
                    )
                }
            }
        }
    }
    AetherSheet(
        visible = state.choosingAudience && state.editingList == null,
        onDismiss = { actions.onChooseAudience(false) },
        modifier = Modifier.testTag(StoryCreatorTestTags.AUDIENCE_SHEET),
        detent = SheetDetent.Expanded,
    ) { AudienceSheet(state, actions) }
    AetherSheet(
        visible = state.choosingAudience && state.editingList != null,
        onDismiss = actions.onCancelList,
        modifier = Modifier.testTag(StoryCreatorTestTags.LIST_EDITOR),
        detent = SheetDetent.Expanded,
    ) { state.editingList?.let { ListEditor(it, actions) } }
}

@Composable
private fun Busy(posting: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = BUSY_SHADE))
            .testTag(StoryCreatorTestTags.BUSY),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically),
    ) {
        BubbleLoader(width = 84.dp)
        Text(
            text = stringResource(if (posting) R.string.studio_posting else R.string.studio_preparing),
            color = CardInk,
            style = AetherTheme.typography.label,
        )
    }
}

@Composable
private fun TopBar(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OverlayPebble(
            icon = AetherIcon.Close,
            label = stringResource(R.string.studio_close),
            onClick = actions.onClose,
            modifier = Modifier.testTag(StoryCreatorTestTags.CLOSE),
        )
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            CreatorMode.entries.forEach { mode ->
                AetherChip(
                    label = stringResource(if (mode == CreatorMode.Text) R.string.studio_mode_text else R.string.studio_mode_photo),
                    selected = state.mode == mode,
                    onClick = { actions.onMode(mode) },
                    modifier = Modifier.testTag(StoryCreatorTestTags.mode(mode)),
                )
            }
        }
        if (state.mode == CreatorMode.Photo && state.photo != null) {
            OverlayPebble(
                icon = AetherIcon.Draw,
                label = stringResource(R.string.studio_edit_photo),
                onClick = actions.onEditPhoto,
                modifier = Modifier.testTag(StoryCreatorTestTags.EDIT_PHOTO),
            )
            OverlayPebble(
                icon = AetherIcon.Delete,
                label = stringResource(R.string.studio_remove_photo),
                onClick = actions.onRemovePhoto,
                modifier = Modifier.testTag(StoryCreatorTestTags.REMOVE_PHOTO),
            )
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

/** The card itself: one writes straight onto the wall, in the size it will be read in. */
@Composable
private fun TextCanvas(state: StoryCreatorUiState, actions: StoryCreatorActions) {
    StoryBackdrop(state.gradient.colors) {
        val hint = stringResource(R.string.studio_text_hint)
        val style = state.font.fittedStyle(state.text.ifEmpty { hint })
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            BasicTextField(
                value = state.text,
                onValueChange = actions.onText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CARD_MARGIN)
                    .semantics { contentDescription = hint }
                    .testTag(StoryCreatorTestTags.TEXT_FIELD),
                textStyle = style,
                cursorBrush = SolidColor(CardInk),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.Center) {
                        if (state.text.isEmpty()) Text(hint, style = style, color = CardInk.copy(alpha = HINT))
                        inner()
                    }
                },
            )
        }
    }
}

@Composable
private fun PhotoCanvas(state: StoryCreatorUiState, actions: StoryCreatorActions) {
    val photo = state.photo
    if (photo == null) {
        PhotoSources(actions)
        return
    }
    Box(Modifier.fillMaxSize()) {
        AsyncImage(
            model = photo.displayUri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().testTag(StoryCreatorTestTags.PHOTO),
        )
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(140.dp).background(TopShade))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(210.dp).background(BottomShade))
        val hint = stringResource(R.string.studio_caption_hint)
        AetherTextField(
            value = state.text,
            onValueChange = actions.onText,
            placeholder = hint,
            singleLine = false,
            maxLines = 4,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 92.dp, start = 16.dp, end = 16.dp)
                .fillMaxWidth()
                .semantics { contentDescription = hint }
                .testTag(StoryCreatorTestTags.CAPTION_FIELD),
        )
    }
}

/** Two bubbles to choose from: the gallery and the camera. */
@Composable
private fun PhotoSources(actions: StoryCreatorActions) {
    Row(
        Modifier.fillMaxSize().padding(bottom = 60.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceBubble(AetherIcon.Photo, R.string.studio_pick_photo, 152.dp, 2.6f, actions.onPickPhoto, StoryCreatorTestTags.PICK_PHOTO)
        SourceBubble(AetherIcon.Camera, R.string.studio_take_photo, 126.dp, 5.9f, actions.onTakePhoto, StoryCreatorTestTags.TAKE_PHOTO)
    }
}

@Composable
private fun SourceBubble(
    icon: AetherIcon,
    @StringRes label: Int,
    size: Dp,
    seed: Float,
    onClick: () -> Unit,
    tag: String,
) {
    val press = rememberPress()
    Column(
        Modifier
            .width(164.dp)
            .squish(press, give = Give.Soft)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(size).soapBubble(flowing = true, seed = seed, press = press), contentAlignment = Alignment.Center) {
            Icon(icon.image, contentDescription = null, tint = CardInk, modifier = Modifier.size(size * 0.3f))
        }
        Text(stringResource(label), style = AetherTheme.typography.label, color = CardInk, textAlign = TextAlign.Center)
    }
}

@Composable
private fun BottomBar(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (state.mode == CreatorMode.Text) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                StoryGradient.entries.forEach { gradient ->
                    WallBead(gradient, gradient == state.gradient) { actions.onGradient(gradient) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                StoryFont.entries.forEach { font ->
                    FontPebble(font, font == state.font) { actions.onFont(font) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AetherTray(
                onClick = { actions.onChooseAudience(true) },
                shape = MatterShape.Capsule,
                matter = AetherTheme.matter.glass,
                modifier = Modifier.weight(1f).testTag(StoryCreatorTestTags.AUDIENCE),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(AetherIcon.Communities.image, contentDescription = null, tint = CardInk, modifier = Modifier.size(20.dp))
                    Text(
                        text = stringResource(R.string.studio_share_with, audienceLabel(state.audience)),
                        style = AetherTheme.typography.label,
                        color = CardInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AetherButton(
                text = stringResource(R.string.studio_post),
                onClick = actions.onPost,
                modifier = Modifier.testTag(StoryCreatorTestTags.POST),
                enabled = state.canPost,
            )
        }
    }
}

/** A pebble that carries a letter in its own voice. */
@Composable
private fun FontPebble(font: StoryFont, selected: Boolean, onClick: () -> Unit) {
    val label = stringResource(R.string.studio_font, stringResource(font.label))
    val press = rememberPress()
    val matter = AetherTheme.matter
    Box(
        modifier = Modifier
            .size(48.dp)
            .squish(press, give = Give.Soft)
            .matter(if (selected) matter.mine else matter.glass, MatterShape.Capsule, press)
            .selectable(selected, remember { MutableInteractionSource() }, indication = null, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(StoryCreatorTestTags.font(font)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = SAMPLE_LETTERS,
            style = font.textStyle(size = 18),
            color = if (selected) AetherTheme.colors.onOutgoingBubble else CardInk,
        )
    }
}

/** A drop of the paint itself. The chosen one is bigger and sits in a ring of film. */
@Composable
private fun WallBead(gradient: StoryGradient, selected: Boolean, onClick: () -> Unit) {
    val label = stringResource(R.string.studio_gradient, stringResource(gradient.label))
    val press = rememberPress()
    val paint = remember(gradient) { Matter(gradient.colors.last(), nacre = 0.4f, gel = true) }
    val bead by animateDpAsState(if (selected) 34.dp else 28.dp, AetherTheme.motion.swipeSnap(), label = "wall-bead")
    Box(
        modifier = Modifier
            .size(48.dp)
            .squish(press, give = Give.Soft)
            .then(if (selected) Modifier.soapBubble(flowing = true, seed = gradient.ordinal * 2.3f, press = press) else Modifier)
            .selectable(selected, remember { MutableInteractionSource() }, indication = null, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(StoryCreatorTestTags.gradient(gradient)),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(bead).matter(paint, MatterShape.Bead, press))
    }
}

@Composable
private fun audienceLabel(audience: StoryAudience): String = stringResource(
    when (audience) {
        StoryAudience.CONTACTS_EXCEPT -> R.string.studio_audience_except
        StoryAudience.CLOSE_FRIENDS -> R.string.studio_audience_close
        StoryAudience.ONLY_SHARE_WITH -> R.string.studio_audience_only
        else -> R.string.studio_audience_all
    },
)

@Composable
private fun AudienceSheet(state: StoryCreatorUiState, actions: StoryCreatorActions) {
    SheetTitle(stringResource(R.string.studio_audience_title))
    StoryCreatorUiState.Audiences.forEach { audience ->
        val selected = state.audience == audience
        val list = StoryCreatorUiState.listOf(audience)
        AetherRow(
            title = audienceLabel(audience),
            subtitle = state.countOf(audience)?.let { pluralStringResource(R.plurals.studio_list_count, it, it) },
            onClick = { actions.onAudience(audience) },
            checked = selected,
            role = Role.RadioButton,
            leading = { SelectionBead(selected) },
            trailing = list?.let { type ->
                {
                    AetherTextButton(
                        onClick = { actions.onEditList(type) },
                        role = TextButtonRole.Quiet,
                        modifier = Modifier.testTag(StoryCreatorTestTags.editList(type)),
                    ) { Text(stringResource(R.string.studio_list_edit)) }
                }
            },
            modifier = Modifier.testTag(StoryCreatorTestTags.audience(audience)),
        )
    }
    AetherButton(
        text = stringResource(R.string.studio_audience_done),
        onClick = { actions.onChooseAudience(false) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp)
            .testTag(StoryCreatorTestTags.AUDIENCE_DONE),
    )
}

@Composable
private fun ColumnScope.ListEditor(editor: AudienceListEditorUi, actions: StoryCreatorActions) {
    val title = when (editor.type) {
        AudienceListType.EXCEPT -> R.string.studio_list_title_except
        AudienceListType.ONLY_SHARE_WITH -> R.string.studio_list_title_only
        else -> R.string.studio_list_title_close
    }
    SheetTitle(stringResource(title))
    if (editor.contacts.isEmpty()) {
        EmptyState(icon = AetherIcon.Communities.image, title = stringResource(R.string.studio_list_empty))
    }
    LazyColumn(Modifier.weight(1f)) {
        items(editor.contacts, key = { it.userId }) { contact ->
            val checked = contact.userId in editor.selected
            AetherRow(
                title = contact.avatar.displayName,
                onClick = { actions.onToggleMember(contact.userId) },
                checked = checked,
                leading = { AetherAvatar(contact.avatar, size = 46.dp, contentDescription = null) },
                trailing = { SelectionBead(checked) },
                modifier = Modifier.testTag(StoryCreatorTestTags.member(contact.userId)),
            )
        }
    }
    AetherButton(
        text = stringResource(R.string.studio_list_save),
        onClick = actions.onSaveList,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .navigationBarsPadding()
            .testTag(StoryCreatorTestTags.LIST_SAVE),
    )
}

private const val SAMPLE_LETTERS = "اب"
private const val HINT = 0.6f
private const val BUSY_SHADE = 0.6f
private val TopShade = Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.45f), 1f to Color.Transparent)
private val BottomShade = Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.62f))
