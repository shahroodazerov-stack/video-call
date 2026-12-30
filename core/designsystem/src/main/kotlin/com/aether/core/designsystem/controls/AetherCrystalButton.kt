package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme

private val CrystalButtonShape: Shape = RoundedCornerShape(18.dp)
private val SecondaryButtonShape: Shape = RoundedCornerShape(18.dp)

private const val PRIMARY_RIM_ENABLED_ALPHA = 0.42f
private const val PRIMARY_RIM_DISABLED_ALPHA = 0.14f
private const val PRIMARY_CAUSTIC_ALPHA = 0.30f
private const val SECONDARY_RIM_ENABLED_ALPHA = 0.32f
private const val SECONDARY_RIM_DISABLED_ALPHA = 0.12f
private const val STATIC_LOADING_PROGRESS = 0.72f

private val PrimaryButtonTactileSpec = TactilePressSpec(
    pressedScale = 0.96f,
    maxTiltDegrees = 4.5f,
    rippleMaxRadiusDp = 136f,
    hapticEvent = HapticEvent.CrystalSendPop,
    sound = TactileSound.CrystalPop,
)

private val SecondaryButtonTactileSpec = TactilePressSpec(
    pressedScale = 0.965f,
    maxTiltDegrees = 4.0f,
    rippleMaxRadiusDp = 124f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Primary hand-cut Nishapur turquoise optical-crystal action button with caustic floor glow, brushed champagne-gold
 * hairline bevel, weighted 3D spring press, fingertip caustic ripple, and [HapticEvent.CrystalSendPop].
 */
@Composable
fun AetherCrystalButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val reducedMotion = AetherTheme.motion.reducedMotion
    val highContrast = LocalAetherHighContrast.current
    val interactive = enabled && !loading
    val contentColor = if (enabled) colors.onOutgoingBubble else colors.inkTertiary
    val rimBorder = when {
        highContrast -> colors.ink
        enabled -> colors.specularHighlight.copy(alpha = PRIMARY_RIM_ENABLED_ALPHA)
        else -> colors.specularHighlight.copy(alpha = PRIMARY_RIM_DISABLED_ALPHA)
    }

    Box(
        modifier = modifier
            .heightIn(min = 52.dp)
            .aetherTactilePress(
                enabled = interactive,
                spec = PrimaryButtonTactileSpec,
                causticColor = colors.causticGlow,
            )
            .opticalCrystalSurface(
                shape = CrystalButtonShape,
                startColor = if (enabled) colors.outgoingBubbleStart else colors.surfaceElevated,
                endColor = if (enabled) colors.outgoingBubbleEnd else colors.surface,
                specularColor = colors.specularHighlight,
                causticColor = colors.causticGlow,
                light = light,
                eco = eco,
                highContrastBorder = rimBorder,
                elevationGlowAlpha = if (enabled) PRIMARY_CAUSTIC_ALPHA else 0f,
            )
            .clip(CrystalButtonShape)
            .clickable(
                enabled = interactive,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 22.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (loading) {
                    ButtonLoadingIndicator(contentColor, staticIndicator = eco || reducedMotion)
                } else {
                    leadingIcon?.invoke()
                }
                Text(
                    text = text,
                    style = AetherTheme.typography.titleSmall,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Secondary carved matte ceramic button with a refined brushed-gold hairline rim and [HapticEvent.CeramicTap].
 */
@Composable
fun AetherSecondaryCeramicButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current
    val contentColor = if (enabled) colors.ink else colors.inkTertiary
    val rimBorder = when {
        highContrast -> colors.ink
        enabled -> colors.specularHighlight.copy(alpha = SECONDARY_RIM_ENABLED_ALPHA)
        else -> colors.specularHighlight.copy(alpha = SECONDARY_RIM_DISABLED_ALPHA)
    }

    Box(
        modifier = modifier
            .heightIn(min = 50.dp)
            .aetherTactilePress(
                enabled = enabled,
                spec = SecondaryButtonTactileSpec,
                causticColor = colors.specularHighlight,
            )
            .carvedCeramicSurface(
                shape = SecondaryButtonShape,
                surfaceColor = if (enabled) colors.surfaceElevated else colors.surface,
                elevatedTint = colors.surfaceElevated,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = rimBorder,
            )
            .clip(SecondaryButtonShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                leadingIcon?.invoke()
                Text(
                    text = text,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ButtonLoadingIndicator(color: androidx.compose.ui.graphics.Color, staticIndicator: Boolean) {
    if (staticIndicator) {
        CircularProgressIndicator(
            progress = { STATIC_LOADING_PROGRESS },
            modifier = Modifier.size(18.dp),
            color = color,
            strokeWidth = 2.dp,
        )
    } else {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            color = color,
            strokeWidth = 2.dp,
        )
    }
}
