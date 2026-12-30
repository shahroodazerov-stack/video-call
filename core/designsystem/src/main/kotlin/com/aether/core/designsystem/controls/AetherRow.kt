package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.matter.swell
import com.aether.core.designsystem.theme.AetherTheme

/**
 * One line of a list. It lies flat on the page and only swells into a pillow while it is pressed.
 *
 * @param checked makes the line a choice that is on or off; [role] then says which kind (check box, switch, radio)
 */
@Composable
fun AetherRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    checked: Boolean? = null,
    role: Role = if (checked == null) Role.Button else Role.Checkbox,
    titleColor: Color = AetherTheme.colors.ink,
    subtitleLines: Int = Int.MAX_VALUE,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val press = rememberPress()
    val colors = AetherTheme.colors
    val touches = remember { MutableInteractionSource() }
    val touch = when {
        onClick == null -> Modifier
        checked == null -> Modifier.clickable(touches, indication = null, enabled = enabled, role = role, onClick = onClick)
        role == Role.RadioButton ->
            Modifier.selectable(checked, touches, indication = null, enabled = enabled, role = role, onClick = onClick)
        else -> Modifier.toggleable(checked, touches, indication = null, enabled = enabled, role = role) { onClick() }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .squish(press, enabled = enabled && onClick != null, give = Give.Stiff)
            .swell(press)
            .then(touch)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = AetherTheme.typography.bodyEmphasis,
                color = if (enabled) titleColor else colors.inkTertiary,
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    subtitle,
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    maxLines = subtitleLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}

/** A small pebble that carries the icon of a row; it is a picture, not a button. */
@Composable
fun IconBead(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    matter: Matter = AetherTheme.matter.control,
    tint: Color = AetherTheme.colors.onControl,
) {
    Box(modifier.size(size).matter(matter, MatterShape.Capsule), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.46f))
    }
}

/** Names the rows below it. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = AetherTheme.typography.label,
        color = AetherTheme.colors.inkSecondary,
        modifier = modifier.padding(start = 18.dp, end = 18.dp, top = 20.dp, bottom = 6.dp).semantics { heading() },
    )
}
