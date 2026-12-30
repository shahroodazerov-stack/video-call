package com.aether.feature.settings.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Dent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterSet
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme

/** One of a few looks to choose from: the look itself, its name, and a bead on the chosen one. */
@Composable
internal fun LookOption(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    width: Dp = 92.dp,
    look: @Composable (press: Dent) -> Unit,
) {
    val press = rememberPress()
    Column(
        modifier
            .width(width)
            .squish(press, give = Give.Soft)
            .selectable(selected, remember { MutableInteractionSource() }, indication = null, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box {
            look(press)
            if (selected) SelectionBead(true, Modifier.align(Alignment.BottomEnd))
        }
        Text(
            label,
            style = AetherTheme.typography.labelSmall,
            color = if (selected) AetherTheme.colors.ink else AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

/** A palette as a small world in a bubble: its canvas, what others write and what you write. */
@Composable
internal fun PaletteWorld(palette: AetherPalette, press: Dent, modifier: Modifier = Modifier, size: Dp = 84.dp) {
    val colors = remember(palette) { AetherColorSchemes.forPalette(palette) }
    val matter = remember(colors) { MatterSet.of(colors) }
    Box(modifier.size(size).soapBubble(filled = true, press = press)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(colors.canvas)) {
            Droplet(matter.theirs, size * 0.44f, size * 0.24f, Modifier.align(Alignment.TopEnd).offset(x = -size * 0.15f, y = size * 0.23f))
            Droplet(
                matter.mine,
                size * 0.52f,
                size * 0.26f,
                Modifier.align(Alignment.BottomStart).offset(x = size * 0.16f, y = -size * 0.2f),
            )
        }
    }
}

@Composable
private fun Droplet(matter: Matter, width: Dp, height: Dp, modifier: Modifier) {
    Box(modifier.size(width, height).matter(matter, MatterShape(height / 2)))
}

/** A colour as a drop of gel, or an empty bubble for "as the app has it". */
@Composable
internal fun ColourDrop(colour: Color?, press: Dent, modifier: Modifier = Modifier) {
    if (colour == null) {
        Box(modifier.size(DROP).soapBubble(press = press), contentAlignment = Alignment.Center) {
            Icon(AetherIcon.Refresh.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(22.dp))
        }
        return
    }
    val gel = remember(colour) { Matter(colour, nacre = 0.5f, gel = true) }
    Box(modifier.size(DROP).matter(gel, MatterShape.Bead, press))
}

private val DROP = 60.dp
