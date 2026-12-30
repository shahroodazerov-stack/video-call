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
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.sheet.AetherSheetState
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
import kotlinx.collections.immutable.ImmutableList

/** Space between the edge of the page and what stands free on it; the rows of a list keep the same distance. */
internal val PageMargin = 18.dp

/**
 * A line of a group page. With [checked] it is a choice that is on or off, and [role] says which kind.
 *
 * @param danger for what cannot be taken back
 */
@Composable
fun GroupsRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
    checked: Boolean? = null,
    role: Role = if (checked == null) Role.Button else Role.Checkbox,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    AetherRow(
        title = title,
        modifier = modifier,
        subtitle = subtitle,
        onClick = onClick,
        enabled = enabled,
        checked = checked,
        role = role,
        titleColor = if (danger) colors.error else colors.ink,
        leading = icon?.let { { IconBead(it, tint = if (danger) colors.error else colors.onControl) } },
        trailing = trailing,
    )
}

/** A line with a switch at its end; the whole line turns it. */
@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) = GroupsRow(
    title = title,
    modifier = modifier,
    icon = icon,
    subtitle = subtitle,
    enabled = enabled,
    checked = checked,
    role = Role.Switch,
    onClick = { onChange(!checked) },
    trailing = { AetherSwitch(checked = checked, onCheckedChange = null, enabled = enabled) },
)

/** Someone in a list: their bubble, their name and what else there is to say about them. */
@Composable
internal fun PersonRow(
    id: String,
    name: String,
    username: String?,
    avatarPath: String?,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = checked?.let { { SelectionBead(it) } },
) = AetherRow(
    title = name,
    subtitle = username?.let(::handleOf),
    modifier = modifier,
    checked = checked,
    enabled = enabled,
    onClick = onClick,
    leading = { AetherAvatar(AvatarUiModel(id, name, avatarPath), size = 48.dp, contentDescription = null) },
    trailing = trailing,
)

/** `@name`, kept in one piece inside a right-to-left line. */
internal fun handleOf(username: String): String = "\u2068@$username\u2069"

/** What someone may do here, in one word; plain members have none. */
@Composable
fun RoleBadge(role: GroupRole, modifier: Modifier = Modifier) {
    val label = when (role) {
        GroupRole.OWNER -> R.string.groups_role_owner
        GroupRole.ADMIN -> R.string.groups_role_admin
        GroupRole.MODERATOR -> R.string.groups_role_moderator
        else -> return
    }
    Text(stringResource(label), style = AetherTheme.typography.label, color = AetherTheme.colors.inkSecondary, modifier = modifier)
}

@Immutable
data class GroupAvatarUi(
    val id: String,
    val name: String,
    val imagePath: String?,
    val members: ImmutableList<AvatarUiModel>,
)

/** The picture of a group when it has one, otherwise its members as a cluster of bubbles, otherwise its initials. */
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

/** Quiet text under or between the rows of a page. */
@Composable
internal fun PageNote(text: String, modifier: Modifier = Modifier, color: Color = AetherTheme.colors.inkSecondary) {
    Text(
        text,
        style = AetherTheme.typography.bodySmall,
        color = color,
        modifier = modifier.padding(horizontal = PageMargin, vertical = 8.dp),
    )
}

/** Stand-ins for the first rows while a page is being read. */
internal fun LazyListScope.loadingRows(count: Int = LOADING_ROWS) {
    items(count, key = { "loading-$it" }) { ChatListItemSkeleton() }
}

/** The big button of a page, at the end of it or floating over its lower edge. */
@Composable
internal fun PageButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    AetherButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        loading = busy,
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 10.dp).then(modifier),
    )
}

/** Asks before something is lost for good. */
@Composable
internal fun ConfirmLoss(title: String, body: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit, modifier: Modifier = Modifier) {
    AetherDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { AetherTextButton(onConfirm, modifier, role = TextButtonRole.Danger) { Text(confirm) } },
        dismissButton = { AetherTextButton(onDismiss) { Text(stringResource(R.string.groups_cancel)) } },
    )
}

private const val LOADING_ROWS = 6
