package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme

/**
 * A shallow slab that holds related things together. With [onClick] the whole slab gives under the finger;
 * without it, it stays still and leaves the touch to what it holds.
 */
@Composable
fun AetherTray(
    modifier: Modifier = Modifier,
    shape: MatterShape = MatterShape.Tray,
    matter: Matter = AetherTheme.matter.tray,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val press = rememberPress()
    val touch = if (onClick == null) {
        Modifier
    } else {
        Modifier.clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick)
    }
    Box(
        modifier = modifier
            .squish(press, enabled = onClick != null, give = Give.Stiff)
            .matter(matter, shape, press)
            .contrastOutline(shape)
            .then(touch),
        content = content,
    )
}
