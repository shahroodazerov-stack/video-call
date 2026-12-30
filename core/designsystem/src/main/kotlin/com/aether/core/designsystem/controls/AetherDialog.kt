package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme

/** Weight of a small text button. */
enum class TextButtonRole {
    /** Words only; for the way out of a dialog. */
    Bare,
    Quiet,
    Primary,
    Danger,
}

/** What a text button is when it does not say so itself; dialogs set it for their two slots. */
private val LocalTextButtonRole = staticCompositionLocalOf { TextButtonRole.Quiet }

/** A question that has to be answered before anything else: one floating slab with at most one filled button. */
@Composable
fun AetherDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    Dialog(onDismissRequest = onDismissRequest) {
        val colors = AetherTheme.colors
        AetherTray(
            modifier = modifier.widthIn(max = 420.dp).fillMaxWidth().riseIn(),
            shape = DialogShape,
            matter = AetherTheme.matter.raised,
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CompositionLocalProvider(LocalContentColor provides colors.ink, LocalTextStyle provides AetherTheme.typography.title) {
                    icon?.invoke()
                    title?.invoke()
                }
                if (text != null) {
                    CompositionLocalProvider(
                        LocalContentColor provides colors.inkSecondary,
                        LocalTextStyle provides AetherTheme.typography.body,
                    ) { Box(Modifier.weight(1f, fill = false)) { text() } }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dismissButton != null) {
                        CompositionLocalProvider(LocalTextButtonRole provides TextButtonRole.Bare, content = dismissButton)
                    }
                    CompositionLocalProvider(LocalTextButtonRole provides TextButtonRole.Primary, content = confirmButton)
                }
            }
        }
    }
}

/** A compact button for words. */
@Composable
fun AetherTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: TextButtonRole = LocalTextButtonRole.current,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val press = rememberPress()
    val skin = when {
        role == TextButtonRole.Bare -> null
        !enabled -> matter.dormant
        role == TextButtonRole.Primary -> matter.mine
        role == TextButtonRole.Danger -> matter.danger
        else -> matter.control
    }
    val ink = when {
        !enabled -> colors.inkTertiary
        role == TextButtonRole.Primary -> colors.onOutgoingBubble
        role == TextButtonRole.Danger -> colors.onSignal
        else -> colors.ink
    }
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .squish(press, enabled = enabled, give = Give.Soft, haptic = HapticEvent.Tap, sound = TactileSound.Tap)
            .then(if (skin == null) Modifier else Modifier.matter(skin, MatterShape.Capsule, press).contrastOutline(MatterShape.Capsule))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink, LocalTextStyle provides AetherTheme.typography.label) { content() }
    }
}

/** [AetherPebble] for an icon that already describes itself. */
@Composable
fun AetherIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    style: PebbleStyle = PebbleStyle.Quiet,
    content: @Composable () -> Unit,
) {
    AetherPebble(
        onClick = onClick,
        contentDescription = null,
        modifier = modifier,
        size = 44.dp,
        style = style,
        enabled = enabled,
    ) { content() }
}

private val DialogShape = MatterShape(34.dp, edge = 20.dp)
