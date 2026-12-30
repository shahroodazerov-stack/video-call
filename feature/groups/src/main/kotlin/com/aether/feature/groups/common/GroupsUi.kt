package com.aether.feature.groups.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.database.model.GroupRole
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AetherGroupAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.sheet.AetherSheetState
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
import kotlinx.collections.immutable.ImmutableList

private val GroupsCardShape = RoundedCornerShape(22.dp)
private val GroupsIconTileShape = RoundedCornerShape(12.dp)
private val GroupsRowTactileSpec = TactilePressSpec(
    pressedScale = 0.985f,
    maxTiltDegrees = 2.4f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/** Smoked-glass floating top bar with a 3D orb back button, title/subtitle stack, and trailing orb actions. */
@Composable
fun GroupsTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(26.dp),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherOrbButton(
                onClick = onBack,
                contentDescription = stringResource(R.string.groups_back),
                size = 40.dp,
                style = OrbStyle.SmokedGlass,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f).padding(end = 4.dp)) {
                Text(
                    title,
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = AetherTheme.typography.caption,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                content = actions,
            )
        }
    }
}

/** Sculpted 3D spherical action orb for smoked-glass headers and section controls. */
@Composable
fun GroupsHeaderOrbAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: OrbStyle = OrbStyle.SmokedGlass,
    enabled: Boolean = true,
) {
    AetherOrbButton(
        onClick = onClick,
        contentDescription = contentDescription,
        modifier = modifier,
        size = 40.dp,
        style = style,
        enabled = enabled,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.inkSecondary,
        modifier = modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp).semantics { heading() },
    )
}

/** Sculpted volcanic basalt / porcelain ceramic card slab with studio bevel lighting. */
@Composable
fun GroupsCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = true,
    horizontalMargin: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    AetherCeramicCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalMargin),
        shape = GroupsCardShape,
        elevated = elevated,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            content = content,
        )
    }
}

/** A tappable settings-style row: sculpted icon tile, title/subtitle, tactile press, optional trailing content. */
@Composable
fun GroupsRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    tint: Color = AetherTheme.colors.accent,
    destructive: Boolean = false,
    onClick: (() -> Unit)? = null,
    tactile: Boolean = onClick != null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = AetherTheme.colors
    val tactileModifier = if (tactile) {
        Modifier.aetherTactilePress(
            enabled = true,
            spec = GroupsRowTactileSpec,
            causticColor = if (destructive) colors.rubyDanger else colors.specularHighlight,
        )
    } else {
        Modifier
    }
    Row(
        Modifier
            .fillMaxWidth()
            .then(tactileModifier)
            .then(modifier)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            val iconTint = if (destructive) colors.error else tint
            Box(
                Modifier
                    .size(38.dp)
                    .clip(GroupsIconTileShape)
                    .background(iconTint.copy(alpha = 0.14f))
                    .border(0.75.dp, iconTint.copy(alpha = 0.28f), GroupsIconTileShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = if (destructive) colors.error else colors.ink)
            if (subtitle != null) Text(subtitle, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
        }
        trailing()
    }
}

/** Primary Nishapur turquoise optical-crystal action button used across group screens. */
@Composable
fun PrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    AetherCrystalButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        loading = busy,
    )
}

/** Compact role chip shown next to staff members. */
@Composable
fun RoleBadge(role: GroupRole, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val (label, tint) = when (role) {
        GroupRole.OWNER -> stringResource(R.string.groups_role_owner) to colors.alert
        GroupRole.ADMIN -> stringResource(R.string.groups_role_admin) to colors.accent
        GroupRole.MODERATOR -> stringResource(R.string.groups_role_moderator) to colors.tickRead
        else -> return
    }
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = tint,
        modifier = modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.14f))
            .border(0.75.dp, tint.copy(alpha = 0.34f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Immutable
data class GroupAvatarUi(
    val id: String,
    val name: String,
    val imagePath: String?,
    val members: ImmutableList<AvatarUiModel>,
)

/** Group icon when set, otherwise the 2×2 member collage, otherwise a monogram. */
@Composable
fun GroupAvatar(model: GroupAvatarUi, modifier: Modifier = Modifier, size: Dp = 48.dp) {
    when {
        model.imagePath != null || model.members.isEmpty() -> AetherAvatar(
            model = AvatarUiModel(id = model.id, displayName = model.name, imageUrl = model.imagePath),
            modifier = modifier,
            size = size,
        )
        else -> AetherGroupAvatar(members = model.members, modifier = modifier, size = size, contentDescription = model.name)
    }
}

/** Sculpted empty / error state card with a headline and a hint. */
@Composable
fun GroupsEmptyState(title: String, hint: String, modifier: Modifier = Modifier) {
    GroupsCard(
        modifier = modifier.padding(vertical = 12.dp),
        elevated = false,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = AetherTheme.typography.title, color = AetherTheme.colors.ink, textAlign = TextAlign.Center)
            if (hint.isNotBlank()) {
                Text(hint, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary, textAlign = TextAlign.Center)
            }
        }
    }
}

/** Sheet state that animates to [detent] while [visible] and hides otherwise. */
@Composable
fun rememberGroupsSheet(visible: Boolean, detent: SheetDetent = SheetDetent.Half): AetherSheetState {
    val sheet = rememberAetherSheetState()
    val motion = AetherTheme.motion
    LaunchedEffect(visible) { sheet.animateTo(if (visible) detent else SheetDetent.Hidden, motion.sheetDetent()) }
    return sheet
}

@Composable
fun groupsFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AetherTheme.colors.accent,
    unfocusedBorderColor = AetherTheme.colors.hairline,
    focusedContainerColor = AetherTheme.colors.surface,
    unfocusedContainerColor = AetherTheme.colors.surface,
    cursorColor = AetherTheme.colors.accent,
)

/**
 * Outlined field with the Aether type scale. The label sits above the field instead of floating inside it: Material's
 * floating label animates between Material type styles whose letter spacing units differ from Aether's, which fails
 * text-style interpolation.
 */
@Composable
fun GroupsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    fieldTag: String = "",
) {
    val colors = AetherTheme.colors
    Column(modifier) {
        Text(
            label,
            style = AetherTheme.typography.caption,
            color = colors.inkSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            textStyle = AetherTheme.typography.body.copy(color = colors.ink),
            shape = RoundedCornerShape(18.dp),
            colors = groupsFieldColors(),
            modifier = Modifier.fillMaxWidth().testTag(fieldTag).semantics { contentDescription = label },
        )
        supporting?.let {
            Text(
                it,
                style = AetherTheme.typography.caption,
                color = colors.inkTertiary,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }
    }
}
