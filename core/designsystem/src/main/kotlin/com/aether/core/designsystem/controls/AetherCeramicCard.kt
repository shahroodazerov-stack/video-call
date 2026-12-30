package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme

private val DefaultCardShape: Shape = RoundedCornerShape(22.dp)
private const val ELEVATED_SPECULAR_WASH = 0.05f

private val CeramicCardTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 3.5f,
    rippleMaxRadiusDp = 120f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Carved basalt / porcelain ceramic card slab with directional studio bevel lighting, subtle micro-grain
 * and optional weighted 3D tactile press when [onClick] is supplied.
 */
@Composable
fun AetherCeramicCard(
    modifier: Modifier = Modifier,
    shape: Shape = DefaultCardShape,
    elevated: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val baseColor = if (elevated) colors.surfaceElevated else colors.surface
    val elevatedTint = if (elevated) {
        lerp(colors.surfaceElevated, colors.specularHighlight, ELEVATED_SPECULAR_WASH)
    } else {
        colors.surfaceElevated
    }
    val interactive = if (onClick != null) {
        Modifier
            .aetherTactilePress(
                enabled = true,
                spec = CeramicCardTactileSpec,
                causticColor = colors.specularHighlight,
            )
    } else {
        Modifier
    }
    val clickModifier = if (onClick != null) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            role = Role.Button,
            onClick = onClick,
        )
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .then(interactive)
            .carvedCeramicSurface(
                shape = shape,
                surfaceColor = baseColor,
                elevatedTint = elevatedTint,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .clip(shape)
            .then(clickModifier),
        content = content,
    )
}
