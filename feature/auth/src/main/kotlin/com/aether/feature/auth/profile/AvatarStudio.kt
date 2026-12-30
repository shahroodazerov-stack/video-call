package com.aether.feature.auth.profile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.draw.clipToBounds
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
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherSlider
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Title
import kotlin.math.roundToInt

/**
 * Placing a photo in a bubble: drag to move it, pinch or slide to zoom. What is inside the bubble is what gets saved;
 * the two small ones show it at the sizes it will have in a profile and in the chat list.
 */
@Composable
internal fun AvatarStudio(studio: StudioState, busy: Boolean, actions: ProfileSetupActions, modifier: Modifier = Modifier) {
    val canvas = AetherTheme.colors.canvas
    val onGesture by rememberUpdatedState(actions.onCropGesture)
    Column(
        modifier
            .fillMaxSize()
            .background(canvas)
            .testTag(ProfileSetupTestTags.STUDIO)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Title(stringResource(R.string.studio_title))
        val viewportLabel = stringResource(R.string.studio_viewport)
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .aspectRatio(1f)
                .soapBubble(filled = true, flowing = true, seed = 1.6f)
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ -> onGesture(pan.x / size.width, pan.y / size.height, zoom) }
                }
                .semantics { contentDescription = viewportLabel }
                .testTag(ProfileSetupTestTags.STUDIO_VIEWPORT),
        ) {
            CropViewport(studio, canvas)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val zoomLabel = stringResource(R.string.studio_zoom)
            AetherSlider(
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
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CroppedPreview(studio.image, studio.rect, Modifier.size(62.dp).soapBubble(filled = true))
                CroppedPreview(studio.image, studio.rect, Modifier.size(38.dp).soapBubble(filled = true))
            }
        }
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherQuietButton(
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

/** The whole photo, cover-scaled and moved by the crop. Outside the round window it fades into the page. */
@Composable
private fun CropViewport(studio: StudioState, page: Color) {
    Canvas(Modifier.fillMaxSize().clipToBounds()) {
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
        val outside = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addOval(Rect(Offset.Zero, size))
        }
        drawPath(outside, page.copy(alpha = OUTSIDE_ALPHA))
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

private const val OUTSIDE_ALPHA = 0.86f
