package com.aether.core.media.album

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.lightbox.ZoomMath
import com.aether.core.designsystem.lightbox.ZoomState
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.thumbnail.MediaThumbnail
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.voice.formatVoiceDuration
import kotlinx.collections.immutable.ImmutableList

/**
 * One album tile. [localUri] is set once the plaintext is on disk (sent items, or downloaded); until then the
 * [thumbHash] placeholder shows. [progress] in [0, 1] draws a transfer ring (null = idle/complete).
 */
@Immutable
data class AlbumItem(
    val key: String,
    val aspectRatio: Float,
    val isVideo: Boolean,
    val localUri: Uri? = null,
    val thumbHash: ThumbHashBytes? = null,
    val durationMs: Long = 0,
    val progress: Float? = null,
    val description: String = "",
)

/**
 * Album bubble: mosaic of 2–10 items with rounded outer corners, per-item progress rings (tap a ring to cancel that
 * item's transfer), video duration chips and an optional shared caption.
 */
@Composable
fun AlbumMosaic(
    items: ImmutableList<AlbumItem>,
    thumbnails: ThumbnailLoader,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier,
    caption: String? = null,
    onCancelTransfer: (Int) -> Unit = {},
    maxHeight: Dp = 420.dp,
    spacing: Dp = 2.dp,
    cornerRadius: Dp = 16.dp,
) {
    val density = LocalDensity.current
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val widthPx = constraints.maxWidth.toFloat()
            val geometry = remember(items.map { it.aspectRatio }, widthPx) {
                with(density) { AlbumLayout.compute(items.map { it.aspectRatio }, widthPx, maxHeight.toPx(), spacing.toPx()) }
            }
            Box(Modifier.fillMaxWidth().height(with(density) { geometry.height.toDp() })) {
                geometry.cells.forEach { cell ->
                    val item = items[cell.index]
                    // offset() is start-relative, so RTL mirrors the mosaic by itself.
                    val x = cell.x
                    Tile(
                        item = item,
                        thumbnails = thumbnails,
                        shape = cellShape(cell.corners, cornerRadius),
                        onClick = { onOpen(cell.index) },
                        onCancel = { onCancelTransfer(cell.index) },
                        modifier = Modifier
                            .offset(with(density) { x.toDp() }, with(density) { cell.y.toDp() })
                            .size(with(density) { cell.width.toDp() }, with(density) { cell.height.toDp() }),
                    )
                }
            }
        }
        if (!caption.isNullOrBlank()) {
            Text(caption, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, modifier = Modifier.padding(8.dp))
        }
    }
}

@Composable
private fun Tile(
    item: AlbumItem,
    thumbnails: ThumbnailLoader,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier
            .clip(shape)
            .background(AetherTheme.colors.surface)
            .clickable(onClick = onClick)
            .semantics { contentDescription = item.description },
    ) {
        item.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
        item.localUri?.let { MediaThumbnail(it, item.isVideo, thumbnails, Modifier.fillMaxSize(), maxEdge = TILE_EDGE) }
        if (item.isVideo && item.durationMs > 0) {
            Text(
                formatVoiceDuration(item.durationMs),
                style = AetherTheme.typography.caption,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = CHIP_ALPHA), RoundedCornerShape(8.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        item.progress?.let { p -> ProgressRing(p, onCancel, Modifier.align(Alignment.Center)) }
    }
}

/** Transfer ring with a cancel glyph; [progress] in [0, 1]. */
@Composable
fun ProgressRing(progress: Float, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val accent = Color.White
    Box(
        modifier
            .size(44.dp)
            .background(Color.Black.copy(alpha = CHIP_ALPHA), CircleShape)
            .clickable(role = Role.Button, onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(36.dp)) {
            val stroke = Stroke(2.5.dp.toPx())
            drawArc(accent.copy(alpha = TRACK_ALPHA), 0f, FULL_TURN, false, style = stroke)
            drawArc(accent, START_ANGLE, progress.coerceIn(MIN_SWEEP, 1f) * FULL_TURN, false, style = stroke)
        }
        Icon(
            AetherIcons.vector(AetherIcon.Close),
            contentDescription = stringResource(R.string.media_transfer_cancel),
            tint = accent,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * Album lightbox: horizontal paging through every album item (RTL-aware), pinch/double-tap zoom per page (paging
 * is disabled while zoomed), and a play affordance for videos.
 */
@Composable
fun AlbumLightbox(
    items: ImmutableList<AlbumItem>,
    initialIndex: Int,
    thumbnails: ThumbnailLoader,
    onPlayVideo: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pager = rememberPagerState(initialPage = initialIndex.coerceIn(0, items.lastIndex)) { items.size }
    var zoomed by remember { mutableStateOf(false) }
    Box(modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pager, userScrollEnabled = !zoomed, key = { items[it].key }) { page ->
            ZoomablePage(
                items[page],
                thumbnails,
                onZoomChanged = { if (page == pager.currentPage) zoomed = it },
                onPlay = { onPlayVideo(page) },
            )
        }
        Text(
            "${pager.currentPage + 1} / ${items.size}",
            style = AetherTheme.typography.telemetry,
            color = Color.White,
            modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(16.dp),
        )
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .safeDrawingPadding()
                .padding(8.dp)
                .size(44.dp)
                .clickable(role = Role.Button, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AetherIcons.vector(AetherIcon.Close), contentDescription = stringResource(R.string.media_album_close), tint = Color.White)
        }
    }
}

@Composable
private fun ZoomablePage(item: AlbumItem, thumbnails: ThumbnailLoader, onZoomChanged: (Boolean) -> Unit, onPlay: () -> Unit) {
    var zoom by remember(item.key) { mutableStateOf(ZoomState.Identity) }
    var container by remember { mutableStateOf(IntSize.Zero) }
    val containerSize = Size(container.width.toFloat(), container.height.toFloat())
    val content = ZoomMath.fit(item.aspectRatio, containerSize)
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(item.key) {
                container = size
                detectTapGestures(onDoubleTap = { tap ->
                    zoom = ZoomMath.doubleTap(zoom, tap, Size(size.width.toFloat(), size.height.toFloat()), content)
                    onZoomChanged(zoom.scale > 1f)
                })
            }
            .pointerInput(item.key) {
                // Only a pinch, or a pan while zoomed in, is ours: an unzoomed one-finger drag stays unconsumed so the
                // pager can swipe to the neighbouring item.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pinching = event.changes.count { it.pressed } > 1
                        if (pinching || zoom.scale > 1f) {
                            val centroid = event.calculateCentroid(useCurrent = false)
                            if (centroid != Offset.Unspecified) {
                                val box = Size(size.width.toFloat(), size.height.toFloat())
                                zoom = ZoomMath.transform(zoom, centroid, event.calculatePan(), event.calculateZoom(), box, content)
                                onZoomChanged(zoom.scale > 1f)
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        Box(
            Modifier
                .size(with(density) { content.width.toDp() }, with(density) { content.height.toDp() })
                .graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y
                },
        ) {
            item.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
            item.localUri?.let { MediaThumbnail(it, item.isVideo, thumbnails, Modifier.fillMaxSize(), maxEdge = FULL_EDGE) }
        }
        if (item.isVideo) {
            Box(
                Modifier.size(64.dp).background(Color.Black.copy(alpha = CHIP_ALPHA), CircleShape)
                    .clickable(role = Role.Button, onClick = onPlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AetherIcons.vector(AetherIcon.Play), contentDescription = stringResource(R.string.media_pip_play), tint = Color.White)
            }
        }
    }
}

/** Cell x positions mirror in RTL and RoundedCornerShape's start/end do too, so the flags map 1:1. */
private fun cellShape(corners: Int, radius: Dp): RoundedCornerShape {
    fun r(flag: Int) = if (corners and flag != 0) radius else InnerCorner
    return RoundedCornerShape(r(AlbumCell.TOP_START), r(AlbumCell.TOP_END), r(AlbumCell.BOTTOM_END), r(AlbumCell.BOTTOM_START))
}

private val InnerCorner = 4.dp

private const val TILE_EDGE = 512
private const val FULL_EDGE = 2048
private const val CHIP_ALPHA = 0.5f
private const val TRACK_ALPHA = 0.3f
private const val FULL_TURN = 360f
private const val START_ANGLE = -90f
private const val MIN_SWEEP = 0.02f
