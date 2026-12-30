package com.aether.feature.settings.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.feature.settings.R

/**
 * Miniature conversation framed inside a beveled smoked-glass mini-phone bezel using the *ambient* Aether theme:
 * live wallpaper, 3D carved-ceramic incoming bubble, and 3D turquoise optical-crystal outgoing bubbles. Wrap it
 * in an `AetherTheme(preferences = …)` to preview unsaved settings. Announced as one summary to screen readers.
 */
@Composable
fun ChatPreviewPane(label: String, modifier: Modifier = Modifier, highlighted: Boolean = false) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current
    val incoming = stringResource(R.string.settings_preview_incoming)
    val outgoingFirst = stringResource(R.string.settings_preview_outgoing_first)
    val outgoingSecond = stringResource(R.string.settings_preview_outgoing_second)
    val time = stringResource(R.string.settings_preview_time)
    val description = stringResource(R.string.settings_preview_description, label)
    val bubbles = remember(incoming, outgoingFirst, outgoingSecond, time) {
        listOf(
            MessageBubbleUiModel("in", incoming, isOutgoing = false, timestamp = time, position = ClusterPosition.Single),
            MessageBubbleUiModel("out1", outgoingFirst, true, time, ClusterPosition.Top, MessageTickStatus.Read),
            MessageBubbleUiModel("out2", outgoingSecond, true, time, ClusterPosition.Bottom, MessageTickStatus.Read),
        )
    }
    val bezelBorder = when {
        highContrast -> colors.ink
        highlighted -> colors.specularHighlight
        else -> colors.hairline.copy(alpha = 0.85f)
    }
    val bezelStrokeWidth = if (highlighted || highContrast) 1.75.dp else 1.dp
    val glowColor = if (colors.isDark) colors.causticGlow else colors.specularHighlight
    val pillBackground = if (colors.isDark) {
        colors.surfaceElevated.copy(alpha = 0.86f)
    } else {
        colors.surface.copy(alpha = 0.92f)
    }

    Box(
        modifier = modifier
            .height(PreviewHeight)
            .drawBehind {
                if (highlighted && !eco) {
                    val spread = 6.dp.toPx()
                    drawRoundRect(
                        brush = Brush.radialGradient(
                            0.0f to glowColor.copy(alpha = 0.24f),
                            0.65f to glowColor.copy(alpha = 0.08f),
                            1.0f to Color.Transparent,
                            center = Offset(size.width / 2f, size.height / 2f),
                            radius = (maxOf(size.width, size.height) * 0.68f).coerceAtLeast(1f),
                        ),
                        topLeft = Offset(-spread, -spread),
                        size = Size(size.width + spread * 2f, size.height + spread * 2f),
                        cornerRadius = CornerRadius(26.dp.toPx(), 26.dp.toPx()),
                    )
                }
            }
            .carvedCeramicSurface(
                shape = OuterBezelShape,
                surfaceColor = lerp(colors.surface, colors.canvas, 0.35f),
                elevatedTint = colors.surfaceElevated,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = bezelBorder,
            )
            .border(bezelStrokeWidth, bezelBorder, OuterBezelShape)
            .padding(3.dp)
            .clip(InnerScreenShape)
            .background(colors.canvas)
            .clearAndSetSemantics { contentDescription = description },
    ) {
        AetherChatWallpaper(Modifier.fillMaxSize())
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .clip(ModePillShape)
                    .background(pillBackground)
                    .border(0.8.dp, colors.specularHighlight.copy(alpha = if (highlighted) 0.55f else 0.24f), ModePillShape)
                    .padding(horizontal = 12.dp, vertical = 3.dp),
            ) {
                Text(
                    text = label,
                    style = AetherTheme.typography.labelSmall,
                    color = if (highlighted) colors.ink else colors.inkSecondary,
                )
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                bubbles.forEach { AetherMessageBubble(it) }
            }
        }
    }
}

private val OuterBezelShape = RoundedCornerShape(22.dp)
private val InnerScreenShape = RoundedCornerShape(19.dp)
private val ModePillShape = RoundedCornerShape(50)
private val PreviewHeight = 248.dp
