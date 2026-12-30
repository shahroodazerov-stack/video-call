package com.aether.feature.auth.profile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalSlider
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.ui.AuthAtelierBackground
import com.aether.feature.auth.ui.AuthConvexAvatarBezel
import kotlin.math.roundToInt

/**
 * The avatar studio: the photo fills a square viewport with a circular mask; drag to move, pinch or slide to zoom.
 * The small convex bezels beside the crystal zoom slider are a live preview of the exact pixels that will be saved,
 * at the sizes the avatar appears in profiles and chat lists.
 */
@Composable
internal fun AvatarStudio(studio: StudioState, busy: Boolean, actions: ProfileSetupActions, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val onGesture by rememberUpdatedState(actions.onCropGesture)
    Box(modifier.fillMaxSize().testTag(ProfileSetupTestTags.STUDIO)) {
        AuthAtelierBackground(spotlightYFraction = 0.24f)
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.studio_title),
                style = AetherTheme.typography.headline,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )
            val viewportLabel = stringResource(R.string.studio_viewport)
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(ViewportShape)
                    .border(1.dp, colors.specularHighlight.copy(alpha = 0.36f), ViewportShape)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            onGesture(pan.x / size.width, pan.y / size.height, zoom)
                        }
                    }
                    .semantics { contentDescription = viewportLabel }
                    .testTag(ProfileSetupTestTags.STUDIO_VIEWPORT),
            ) {
                CropViewport(studio, colors.canvas.copy(alpha = SCRIM_ALPHA), colors.specularHighlight)
            }
            AetherCeramicCard(shape = ControlsCardShape, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val zoomLabel = stringResource(R.string.studio_zoom)
                    AetherCrystalSlider(
                        value = studio.crop.zoom,
                        onValueChange = actions.onZoomChanged,
                        valueRange = 1f..AvatarCrop.MAX_ZOOM,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { contentDescription = zoomLabel }
                            .testTag(ProfileSetupTestTags.STUDIO_ZOOM),
                    )
                    val previewLabel = stringResource(R.string.studio_preview)
                    Row(
                        modifier = Modifier
                            .semantics(mergeDescendants = true) { contentDescription = previewLabel }
                            .testTag(ProfileSetupTestTags.STUDIO_PREVIEW),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AuthConvexAvatarBezel(size = 58.dp) {
                            CroppedPreview(studio.image, studio.rect, Modifier.fillMaxSize())
                        }
                        AuthConvexAvatarBezel(size = 36.dp) {
                            CroppedPreview(studio.image, studio.rect, Modifier.fillMaxSize())
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AetherSecondaryCeramicButton(
                    text = stringResource(R.string.studio_cancel),
                    onClick = actions.onStudioCancelled,
                    enabled = !busy,
                    modifier = Modifier.testTag(ProfileSetupTestTags.STUDIO_CANCEL),
                )
                Box(Modifier.weight(1f)) {
                    PrimaryButton(
                        text = stringResource(R.string.studio_use),
                        enabled = !busy,
                        tag = ProfileSetupTestTags.STUDIO_USE,
                        onClick = actions.onCropConfirmed,
                        loading = busy,
                    )
                }
            }
        }
    }
}

/** The whole photo, cover-scaled and moved by the crop, under a scrim with a circular window and gold ring. */
@Composable
private fun CropViewport(studio: StudioState, scrim: Color, ring: Color) {
    Canvas(Modifier.fillMaxSize()) {
        val viewport = size.minDimension
        val crop = studio.crop
        val scale = AvatarCrop.baseScale(crop, viewport) * crop.zoom
        val width = crop.imageWidth * scale
        val height = crop.imageHeight * scale
        val left = viewport / 2f + crop.offsetX * viewport - width / 2f
        val top = viewport / 2f + crop.offsetY * viewport - height / 2f
        drawImage(
            image = studio.image,
            dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
            dstSize = IntSize(width.roundToInt(), height.roundToInt()),
            filterQuality = FilterQuality.High,
        )
        val window = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addOval(Rect(Offset.Zero, size))
        }
        drawPath(window, scrim)
        drawCircle(ring, radius = viewport / 2f - RING_WIDTH_PX / 2f, style = Stroke(RING_WIDTH_PX))
    }
}

/** Draws the crop's source square of [image] into a circle: the same pixels the saved avatar will contain. */
@Composable
internal fun CroppedPreview(image: ImageBitmap, rect: CropRect, modifier: Modifier = Modifier) {
    Canvas(modifier.clip(CircleShape)) {
        val side = rect.size.roundToInt().coerceIn(1, minOf(image.width, image.height))
        val x = rect.left.roundToInt().coerceIn(0, image.width - side)
        val y = rect.top.roundToInt().coerceIn(0, image.height - side)
        drawImage(
            image = image,
            srcOffset = IntOffset(x, y),
            srcSize = IntSize(side, side),
            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
            filterQuality = FilterQuality.High,
        )
    }
}

private val ViewportShape = RoundedCornerShape(24.dp)
private val ControlsCardShape = RoundedCornerShape(22.dp)
private const val SCRIM_ALPHA = 0.64f
private const val RING_WIDTH_PX = 3.5f
