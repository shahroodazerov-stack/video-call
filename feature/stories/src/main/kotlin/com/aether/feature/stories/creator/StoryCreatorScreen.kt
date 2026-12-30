package com.aether.feature.stories.creator

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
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
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.glass.aetherGlassSource
import com.aether.core.designsystem.glass.rememberAetherGlassState
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryCinemaObsidian
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGlassElevatedTint
import com.aether.feature.stories.common.StoryGlassTint
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.common.StoryIvory
import com.aether.feature.stories.common.StoryPillGlassSpec
import com.aether.feature.stories.common.StorySheetGlassSpec
import com.aether.feature.stories.common.StorySheetGrabber
import com.aether.feature.stories.common.StoryToolbarGlassSpec
import com.aether.feature.stories.common.storyAtmosphereCanvas
import com.aether.feature.stories.common.storyCinemaColors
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

private const val FONT_SAMPLE_GLYPH = "اب"
private const val STATIC_PROGRESS_FRACTION = 0.72f

private val CreatorSheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
private val ToolbarTrayShape = RoundedCornerShape(24.dp)
private val SourceCardShape = RoundedCornerShape(22.dp)
private val CaptionPillShape = RoundedCornerShape(20.dp)

private val PhotoTopVignette = Brush.verticalGradient(
    0.0f to Color.Black.copy(alpha = 0.44f),
    1.0f to Color.Transparent,
)
private val PhotoBottomVignette = Brush.verticalGradient(
    0.0f to Color.Transparent,
    1.0f to Color.Black.copy(alpha = 0.62f),
)

private val DetentTactileSpec = TactilePressSpec(
    pressedScale = 0.94f,
    maxTiltDegrees = 5.0f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

private val StudioPillTactileSpec = TactilePressSpec(
    pressedScale = 0.972f,
    maxTiltDegrees = 3.5f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/** The creator studio; pickers, the camera and the overlay editor are launched by [StoryCreatorRoute]. */
@Composable
fun StoryCreatorScreen(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier = Modifier) {
    val haze = rememberAetherGlassState()
    val cinemaColors = storyCinemaColors()

    CompositionLocalProvider(LocalAetherHazeState provides haze) {
        Box(modifier.fillMaxSize().background(StoryCinemaObsidian).testTag(StoryCreatorTestTags.ROOT)) {
            CompositionLocalProvider(LocalAetherColors provides cinemaColors) {
                Box(Modifier.fillMaxSize().aetherGlassSource(haze)) {
                    when (state.mode) {
                        CreatorMode.Text -> TextCanvas(state, actions)
                        CreatorMode.Photo -> PhotoCanvas(state, actions)
                    }
                }
                TopBar(state, actions, Modifier.align(Alignment.TopCenter))
                BottomBar(state, actions, Modifier.align(Alignment.BottomCenter))
                state.error?.let { error ->
                    ErrorBanner(
                        error = error,
                        onDismiss = actions.onDismissError,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
                if (state.preparing || state.posting) {
                    BusyOverlay(posting = state.posting)
                }
            }
            if (state.choosingAudience) {
                val editor = state.editingList
                if (editor == null) {
                    AudienceSheet(state, actions, Modifier.align(Alignment.BottomCenter))
                } else {
                    ListEditor(editor, actions, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }
}

@Composable
private fun ErrorBanner(@StringRes error: Int, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = 68.dp, start = 16.dp, end = 16.dp)
            .clickable(onClick = onDismiss)
            .testTag(StoryCreatorTestTags.ERROR),
        shape = RoundedCornerShape(18.dp),
        tint = StoryGlassElevatedTint,
        spec = StoryPillGlassSpec,
        shadowElevation = 10.dp,
        border = colors.rubyDanger.copy(alpha = 0.55f),
    ) {
        Text(
            text = stringResource(error),
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            style = AetherTheme.typography.body,
            color = StoryIvory,
        )
    }
}

@Composable
private fun BusyOverlay(posting: Boolean) {
    val colors = AetherTheme.colors
    val staticIndicator = AetherTheme.ecoMode || AetherTheme.motion.reducedMotion
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .testTag(StoryCreatorTestTags.BUSY),
        contentAlignment = Alignment.Center,
    ) {
        AetherGlassSurface(
            shape = RoundedCornerShape(22.dp),
            tint = StoryGlassElevatedTint,
            spec = StoryToolbarGlassSpec,
            shadowElevation = 16.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (staticIndicator) {
                    CircularProgressIndicator(
                        progress = { STATIC_PROGRESS_FRACTION },
                        color = colors.causticGlow,
                        strokeWidth = 3.dp,
                    )
                } else {
                    CircularProgressIndicator(color = colors.causticGlow, strokeWidth = 3.dp)
                }
                Text(
                    text = stringResource(if (posting) R.string.studio_posting else R.string.studio_preparing),
                    color = StoryIvory,
                    style = AetherTheme.typography.label,
                )
            }
        }
    }
}

@Composable
private fun TopBar(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AetherOrbButton(
            onClick = actions.onClose,
            contentDescription = stringResource(R.string.studio_close),
            modifier = Modifier.testTag(StoryCreatorTestTags.CLOSE),
            size = 42.dp,
            style = OrbStyle.SmokedGlass,
            haptic = HapticEvent.CeramicTap,
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.weight(1f))
        ModeSelectorPill(currentMode = state.mode, onSelect = actions.onMode)
        Spacer(Modifier.weight(1f))
        if (state.mode == CreatorMode.Photo && state.photo != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                AetherOrbButton(
                    onClick = actions.onEditPhoto,
                    contentDescription = stringResource(R.string.studio_edit_photo),
                    modifier = Modifier.testTag(StoryCreatorTestTags.EDIT_PHOTO),
                    size = 42.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.Draw, contentDescription = null, modifier = Modifier.size(19.dp))
                }
                AetherOrbButton(
                    onClick = actions.onRemovePhoto,
                    contentDescription = stringResource(R.string.studio_remove_photo),
                    modifier = Modifier.testTag(StoryCreatorTestTags.REMOVE_PHOTO),
                    size = 42.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        } else {
            Spacer(Modifier.size(42.dp))
        }
    }
}

@Composable
private fun ModeSelectorPill(currentMode: CreatorMode, onSelect: (CreatorMode) -> Unit) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    AetherGlassSurface(
        shape = CircleShape,
        tint = StoryGlassTint,
        spec = StoryPillGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CreatorMode.entries.forEach { mode ->
                val selected = currentMode == mode
                val tabInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .aetherTactilePress(
                            enabled = true,
                            spec = DetentTactileSpec,
                            causticColor = if (selected) colors.causticGlow else colors.specularHighlight,
                        )
                        .then(
                            if (selected) {
                                Modifier.opticalCrystalSurface(
                                    shape = CircleShape,
                                    startColor = colors.outgoingBubbleStart,
                                    endColor = colors.outgoingBubbleEnd,
                                    specularColor = colors.specularHighlight,
                                    causticColor = colors.causticGlow,
                                    light = light,
                                    eco = eco,
                                    highContrastBorder = colors.specularHighlight.copy(alpha = 0.36f),
                                    elevationGlowAlpha = 0.24f,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clip(CircleShape)
                        .selectable(
                            selected = selected,
                            interactionSource = tabInteraction,
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(mode) },
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag(StoryCreatorTestTags.mode(mode)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(if (mode == CreatorMode.Text) R.string.studio_mode_text else R.string.studio_mode_photo),
                        style = AetherTheme.typography.label,
                        color = if (selected) colors.onOutgoingBubble else StoryIvory.copy(alpha = 0.80f),
                    )
                }
            }
        }
    }
}

@Composable
private fun TextCanvas(state: StoryCreatorUiState, actions: StoryCreatorActions) {
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .storyAtmosphereCanvas(state.gradient.colors, light, eco),
        contentAlignment = Alignment.Center,
    ) {
        val hint = stringResource(R.string.studio_text_hint)
        BasicTextField(
            value = state.text,
            onValueChange = actions.onText,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp)
                .semantics { contentDescription = hint }
                .testTag(StoryCreatorTestTags.TEXT_FIELD),
            textStyle = state.font.textStyle(),
            cursorBrush = SolidColor(StoryIvory),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.Center) {
                    if (state.text.isEmpty()) {
                        Text(hint, style = state.font.textStyle(), color = StoryIvory.copy(alpha = 0.62f))
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
private fun PhotoCanvas(state: StoryCreatorUiState, actions: StoryCreatorActions) {
    val photo = state.photo
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    if (photo == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(StoryCinemaObsidian)
                .drawBehind {
                    if (!eco) {
                        val radius = max(size.width, size.height) * 0.62f
                        drawRect(
                            brush = Brush.radialGradient(
                                0.0f to colors.causticGlow.copy(alpha = 0.14f),
                                0.52f to Color.Transparent,
                                center = Offset(size.width * 0.5f, size.height * 0.38f),
                                radius = radius.coerceAtLeast(1f),
                            ),
                        )
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SourceCard(
                    icon = Icons.Rounded.AddPhotoAlternate,
                    label = R.string.studio_pick_photo,
                    tag = StoryCreatorTestTags.PICK_PHOTO,
                    accentStyle = OrbStyle.TurquoiseCrystal,
                    onClick = actions.onPickPhoto,
                )
                SourceCard(
                    icon = Icons.Rounded.PhotoCamera,
                    label = R.string.studio_take_photo,
                    tag = StoryCreatorTestTags.TAKE_PHOTO,
                    accentStyle = OrbStyle.BrushedGold,
                    onClick = actions.onTakePhoto,
                )
            }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        AsyncImage(
            model = photo.displayUri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().testTag(StoryCreatorTestTags.PHOTO),
        )
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(128.dp).background(PhotoTopVignette))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(180.dp).background(PhotoBottomVignette))
        val hint = stringResource(R.string.studio_caption_hint)
        AetherGlassSurface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 86.dp, start = 20.dp, end = 20.dp)
                .fillMaxWidth(),
            shape = CaptionPillShape,
            tint = StoryGlassTint,
            spec = StoryPillGlassSpec,
            shadowElevation = 10.dp,
        ) {
            BasicTextField(
                value = state.text,
                onValueChange = actions.onText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .semantics { contentDescription = hint }
                    .testTag(StoryCreatorTestTags.CAPTION_FIELD),
                textStyle = AetherTheme.typography.body.copy(color = StoryIvory, textAlign = TextAlign.Center),
                cursorBrush = SolidColor(colors.causticGlow),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.Center) {
                        if (state.text.isEmpty()) {
                            Text(hint, style = AetherTheme.typography.body, color = StoryIvory.copy(alpha = 0.64f))
                        }
                        inner()
                    }
                },
            )
        }
    }
}

@Composable
private fun SourceCard(
    icon: ImageVector,
    @StringRes label: Int,
    tag: String,
    accentStyle: OrbStyle,
    onClick: () -> Unit,
) {
    val colors = AetherTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val orbBrush = remember(colors, accentStyle) {
        when (accentStyle) {
            OrbStyle.TurquoiseCrystal -> Brush.radialGradient(
                0.0f to lerp(colors.outgoingBubbleEnd, Color.White, 0.24f),
                0.62f to colors.outgoingBubbleEnd,
                1.0f to colors.outgoingBubbleStart,
            )
            else -> Brush.radialGradient(
                0.0f to lerp(colors.specularHighlight, Color.White, 0.34f),
                0.62f to colors.specularHighlight,
                1.0f to Color(0xFF6B532B),
            )
        }
    }
    val iconTint = if (accentStyle == OrbStyle.TurquoiseCrystal) colors.onOutgoingBubble else StoryCinemaObsidian

    AetherCeramicCard(
        modifier = Modifier
            .fillMaxWidth()
            .aetherTactilePress(
                enabled = true,
                spec = StudioPillTactileSpec,
                causticColor = if (accentStyle == OrbStyle.TurquoiseCrystal) colors.causticGlow else colors.specularHighlight,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .testTag(tag),
        shape = SourceCardShape,
        elevated = true,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 68.dp)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(orbBrush),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(16.dp))
            Text(
                text = stringResource(label),
                style = AetherTheme.typography.bodyEmphasis,
                color = StoryIvory,
            )
        }
    }
}

@Composable
private fun BottomBar(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier) {
    val colors = AetherTheme.colors
    val audienceInteraction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.mode == CreatorMode.Text) {
            AetherGlassSurface(
                modifier = Modifier.fillMaxWidth(),
                shape = ToolbarTrayShape,
                tint = StoryGlassTint,
                spec = StoryToolbarGlassSpec,
                shadowElevation = 12.dp,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StoryFont.entries.forEach { font ->
                            FontOrbChip(font, font == state.font) { actions.onFont(font) }
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StoryGradient.entries.forEach { gradient ->
                            GradientGemDot(gradient, gradient == state.gradient) { actions.onGradient(gradient) }
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AetherGlassSurface(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .aetherTactilePress(
                        enabled = true,
                        spec = StudioPillTactileSpec,
                        causticColor = colors.specularHighlight,
                    )
                    .clickable(
                        interactionSource = audienceInteraction,
                        indication = null,
                        role = Role.Button,
                        onClick = { actions.onChooseAudience(true) },
                    )
                    .testTag(StoryCreatorTestTags.AUDIENCE),
                shape = CircleShape,
                tint = StoryGlassTint,
                spec = StoryPillGlassSpec,
                shadowElevation = 10.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Group,
                        contentDescription = null,
                        tint = colors.specularHighlight,
                        modifier = Modifier.size(19.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.studio_share_with, audienceLabel(state.audience)),
                        style = AetherTheme.typography.label,
                        color = StoryIvory,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AetherCrystalButton(
                text = stringResource(R.string.studio_post),
                onClick = actions.onPost,
                modifier = Modifier.testTag(StoryCreatorTestTags.POST),
                enabled = state.canPost,
            )
        }
    }
}

@Composable
private fun FontOrbChip(font: StoryFont, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val label = stringResource(R.string.studio_font, font.name)
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .aetherTactilePress(
                enabled = true,
                spec = DetentTactileSpec,
                causticColor = if (selected) colors.causticGlow else colors.specularHighlight,
            )
            .then(
                if (selected) {
                    Modifier.opticalCrystalSurface(
                        shape = CircleShape,
                        startColor = colors.outgoingBubbleStart,
                        endColor = colors.outgoingBubbleEnd,
                        specularColor = colors.specularHighlight,
                        causticColor = colors.causticGlow,
                        light = light,
                        eco = eco,
                        highContrastBorder = colors.specularHighlight.copy(alpha = 0.45f),
                        elevationGlowAlpha = 0.22f,
                    )
                } else {
                    Modifier.background(StoryGlassElevatedTint, CircleShape)
                },
            )
            .clip(CircleShape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { contentDescription = label }
            .testTag(StoryCreatorTestTags.font(font)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = FONT_SAMPLE_GLYPH,
            style = font.textStyle(size = 16),
            color = if (selected) colors.onOutgoingBubble else StoryIvory.copy(alpha = 0.86f),
        )
    }
}

@Composable
private fun GradientGemDot(gradient: StoryGradient, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val label = stringResource(R.string.studio_gradient, gradient.name)
    val interactionSource = remember { MutableInteractionSource() }
    val stops = gradient.colors
    val startGem = stops.firstOrNull() ?: StoryCinemaObsidian
    val endGem = stops.lastOrNull() ?: StoryCinemaObsidian

    Box(
        modifier = Modifier
            .size(38.dp)
            .aetherTactilePress(
                enabled = true,
                spec = DetentTactileSpec,
                causticColor = if (selected) colors.specularHighlight else startGem,
            )
            .clip(CircleShape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics { contentDescription = label }
            .testTag(StoryCreatorTestTags.gradient(gradient)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val outerRadius = size.minDimension * 0.5f
            val gemRadius = if (selected) outerRadius * 0.78f else outerRadius * 0.84f
            val tx = SpatialLightMath.clampTilt(light.tiltX)
            val ty = SpatialLightMath.clampTilt(light.tiltY)
            val lightFocus = Offset(center.x + tx * gemRadius * 0.42f, center.y + ty * gemRadius * 0.42f)

            if (selected) {
                val haloStroke = Stroke(width = 2.dp.toPx())
                drawCircle(
                    brush = Brush.linearGradient(
                        0.0f to lerp(colors.specularHighlight, Color.White, 0.36f),
                        0.55f to colors.specularHighlight,
                        1.0f to colors.causticGlow,
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                    radius = (outerRadius - haloStroke.width * 0.5f).coerceAtLeast(1f),
                    center = center,
                    style = haloStroke,
                )
            }
            // Sculpted 3D gemstone body with specular highlight and deep rim.
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to lerp(startGem, Color.White, 0.38f),
                    0.42f to startGem,
                    0.85f to endGem,
                    1.0f to lerp(endGem, Color.Black, 0.45f),
                    center = lightFocus,
                    radius = (gemRadius * 1.48f).coerceAtLeast(1f),
                ),
                radius = gemRadius,
                center = center,
            )
            if (!eco) {
                drawOval(
                    brush = Brush.verticalGradient(
                        0.0f to Color.White.copy(alpha = 0.44f),
                        0.60f to Color.White.copy(alpha = 0.06f),
                        1.0f to Color.Transparent,
                        startY = center.y - gemRadius * 0.90f,
                        endY = center.y + gemRadius * 0.08f,
                    ),
                    topLeft = Offset(center.x - gemRadius * 0.62f, center.y - gemRadius * 0.86f),
                    size = Size(gemRadius * 1.24f, gemRadius * 0.68f),
                )
            }
            drawCircle(
                color = Color.White.copy(alpha = if (selected) 0.48f else 0.28f),
                radius = (gemRadius - 0.5.dp.toPx()).coerceAtLeast(1f),
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )
        }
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
private fun AudienceSheet(state: StoryCreatorUiState, actions: StoryCreatorActions, modifier: Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(StoryCreatorTestTags.AUDIENCE_SHEET),
        shape = CreatorSheetShape,
        tint = colors.surfaceGlass,
        spec = StorySheetGlassSpec,
        shadowElevation = 18.dp,
        border = colors.hairline,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            StorySheetGrabber()
            Text(
                text = stringResource(R.string.studio_audience_title),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                style = AetherTheme.typography.title,
                color = colors.ink,
            )
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StoryCreatorUiState.Audiences.forEach { audience ->
                    AudienceOptionCard(
                        audience = audience,
                        selected = state.audience == audience,
                        memberCount = state.countOf(audience),
                        onSelect = { actions.onAudience(audience) },
                        onEditList = StoryCreatorUiState.listOf(audience)?.let { type ->
                            { actions.onEditList(type) }
                        },
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            AetherCrystalButton(
                text = stringResource(R.string.studio_audience_done),
                onClick = { actions.onChooseAudience(false) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(StoryCreatorTestTags.AUDIENCE_DONE),
            )
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun AudienceOptionCard(
    audience: StoryAudience,
    selected: Boolean,
    memberCount: Int?,
    onSelect: () -> Unit,
    onEditList: (() -> Unit)?,
) {
    val colors = AetherTheme.colors
    val rowInteraction = remember { MutableInteractionSource() }
    val listType = StoryCreatorUiState.listOf(audience)
    AetherCeramicCard(
        modifier = Modifier
            .fillMaxWidth()
            .aetherTactilePress(
                enabled = true,
                spec = DetentTactileSpec,
                causticColor = if (selected) colors.causticGlow else colors.specularHighlight,
            )
            .selectable(
                selected = selected,
                interactionSource = rowInteraction,
                indication = null,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .testTag(StoryCreatorTestTags.audience(audience)),
        shape = RoundedCornerShape(18.dp),
        elevated = selected,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = colors.accent,
                    unselectedColor = colors.inkTertiary,
                ),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(audienceLabel(audience), style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
                memberCount?.let { count ->
                    Text(
                        text = pluralStringResource(R.plurals.studio_list_count, count, count),
                        style = AetherTheme.typography.caption,
                        color = colors.inkSecondary,
                    )
                }
            }
            if (listType != null && onEditList != null) {
                TextButton(
                    onClick = onEditList,
                    modifier = Modifier.testTag(StoryCreatorTestTags.editList(listType)),
                ) {
                    Text(
                        text = stringResource(R.string.studio_list_edit),
                        style = AetherTheme.typography.label,
                        color = colors.accent,
                    )
                }
            }
        }
    }
}

@Composable
private fun ListEditor(editor: AudienceListEditorUi, actions: StoryCreatorActions, modifier: Modifier) {
    val colors = AetherTheme.colors
    val title = when (editor.type) {
        AudienceListType.EXCEPT -> R.string.studio_list_title_except
        AudienceListType.ONLY_SHARE_WITH -> R.string.studio_list_title_only
        else -> R.string.studio_list_title_close
    }
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 580.dp)
            .testTag(StoryCreatorTestTags.LIST_EDITOR),
        shape = CreatorSheetShape,
        tint = colors.surfaceGlass,
        spec = StorySheetGlassSpec,
        shadowElevation = 18.dp,
        border = colors.hairline,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            StorySheetGrabber()
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AetherOrbButton(
                    onClick = actions.onCancelList,
                    contentDescription = stringResource(R.string.stories_close),
                    size = 38.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(title),
                    modifier = Modifier.weight(1f),
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                AetherCrystalButton(
                    text = stringResource(R.string.studio_list_save),
                    onClick = actions.onSaveList,
                    modifier = Modifier.testTag(StoryCreatorTestTags.LIST_SAVE),
                )
            }
            if (editor.contacts.isEmpty()) {
                AetherCeramicCard(shape = RoundedCornerShape(18.dp)) {
                    Text(
                        text = stringResource(R.string.studio_list_empty),
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        style = AetherTheme.typography.body,
                        color = colors.inkSecondary,
                    )
                }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(editor.contacts, key = { it.userId }) { contact ->
                    MemberCheckboxCard(
                        contact = contact,
                        checked = contact.userId in editor.selected,
                        onToggle = { actions.onToggleMember(contact.userId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MemberCheckboxCard(contact: StudioContactUi, checked: Boolean, onToggle: () -> Unit) {
    val colors = AetherTheme.colors
    val toggleInteraction = remember { MutableInteractionSource() }
    AetherCeramicCard(
        modifier = Modifier
            .fillMaxWidth()
            .aetherTactilePress(
                enabled = true,
                spec = DetentTactileSpec,
                causticColor = if (checked) colors.causticGlow else colors.specularHighlight,
            )
            .toggleable(
                value = checked,
                interactionSource = toggleInteraction,
                indication = null,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .testTag(StoryCreatorTestTags.member(contact.userId)),
        shape = RoundedCornerShape(18.dp),
        elevated = checked,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherAvatar(contact.avatar, size = 40.dp, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Text(
                text = contact.avatar.displayName,
                modifier = Modifier.weight(1f),
                style = AetherTheme.typography.bodyEmphasis,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = colors.accent,
                    uncheckedColor = colors.inkTertiary,
                    checkmarkColor = colors.onAccent,
                ),
            )
        }
    }
}
