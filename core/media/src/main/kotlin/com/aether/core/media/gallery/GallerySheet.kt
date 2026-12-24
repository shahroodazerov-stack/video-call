package com.aether.core.media.gallery

import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.AetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.album.AlbumLayout
import com.aether.core.media.image.ImageSendQuality
import com.aether.core.media.network.MediaNetworkProfile
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.thumbnail.MediaThumbnail
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.trim.formatApproxBytes
import com.aether.core.media.voice.formatVoiceDuration
import java.util.concurrent.TimeUnit
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** What the user chose: the picked items (gallery order of selection), the image quality toggle and the caption, if any. */
class GallerySelection(val uris: ImmutableList<Uri>, val quality: ImageSendQuality, val caption: String? = null)

/**
 * Frosted gallery bottom sheet: recent photos/videos from MediaStore (live-refreshing), numbered multi-select up to
 * an album of 10, an HD toggle and a live data-cost line ("~42 KB on 2G · ~1.8 MB HD"). "All photos" opens the
 * system Photo Picker (no permission needed); without media permission the sheet offers access or the picker.
 * [captions] adds a caption field; only callers that send [GallerySelection.caption] may turn it on.
 */
@Composable
fun GalleryPickerSheet(
    state: AetherSheetState,
    gallery: MediaStoreGallery,
    thumbnails: ThumbnailLoader,
    network: MediaNetworkProfileSource,
    onSend: (GallerySelection) -> Unit,
    onDismiss: () -> Unit,
    captions: Boolean = false,
) {
    AetherBottomSheet(state, onDismissRequest = onDismiss) {
        GalleryContent(gallery, thumbnails, network, captions, onSend)
    }
}

@Composable
private fun GalleryContent(
    gallery: MediaStoreGallery,
    thumbnails: ThumbnailLoader,
    network: MediaNetworkProfileSource,
    captions: Boolean,
    onSend: (GallerySelection) -> Unit,
) {
    val context = LocalContext.current
    var access by remember { mutableStateOf(GalleryPermissions.access(context)) }
    var items by remember { mutableStateOf<ImmutableList<GalleryItem>>(persistentListOf()) }
    var selected by remember { mutableStateOf<List<GalleryItem>>(emptyList()) }
    var quality by remember { mutableStateOf(ImageSendQuality.STANDARD) }
    var caption by rememberSaveable { mutableStateOf("") }
    var reloadToken by remember { mutableIntStateOf(0) }
    val link by network.state.collectAsStateWithLifecycle()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        access = GalleryPermissions.access(context)
        reloadToken++
    }
    // Access may have been changed in the system settings meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access = GalleryPermissions.access(context) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(AlbumLayout.MAX_ITEMS)) { uris ->
        if (uris.isNotEmpty()) onSend(GallerySelection(uris.toImmutableList(), quality))
    }
    LaunchedEffect(access, reloadToken) {
        if (access != GalleryAccess.NONE) items = gallery.page(0).toImmutableList()
    }
    LaunchedEffect(access) {
        if (access != GalleryAccess.NONE) gallery.changes().collect { reloadToken++ }
    }
    val grid = rememberLazyGridState()
    val nearEnd by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) > items.size - PAGE_AHEAD } }
    LaunchedEffect(nearEnd, items.size) {
        if (nearEnd && items.size >= MediaStoreGallery.PAGE_SIZE && items.size % MediaStoreGallery.PAGE_SIZE == 0) {
            items = (items + gallery.page(items.size)).distinctBy { it.uri }.toImmutableList()
        }
    }
    val cost = remember(selected, link.profile, quality) { DataCostEstimator.estimate(selected, link.profile, quality) }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.media_gallery_title), style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
            Box(Modifier.weight(1f))
            Chip(stringResource(R.string.media_gallery_system_picker), selected = false) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            }
        }
        when (access) {
            GalleryAccess.NONE -> AccessPrompt(refused = reloadToken > 0) { permissions.launch(GalleryPermissions.required()) }
            GalleryAccess.PARTIAL, GalleryAccess.FULL -> {
                if (access == GalleryAccess.PARTIAL) {
                    Text(
                        stringResource(R.string.media_gallery_manage),
                        style = AetherTheme.typography.label,
                        color = AetherTheme.colors.accent,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .clickable(role = Role.Button) { permissions.launch(GalleryPermissions.required()) },
                    )
                }
                LazyVerticalGrid(
                    GridCells.Adaptive(CELL),
                    state = grid,
                    contentPadding = PaddingValues(2.dp),
                    modifier = Modifier.weight(1f, fill = false),
                ) {
                    items(items, key = { it.uri.toString() }) { item ->
                        val order = selected.indexOfFirst { it.uri == item.uri }
                        GalleryCell(item, order, thumbnails) {
                            selected = when {
                                order >= 0 -> selected.filterNot { it.uri == item.uri }
                                selected.size < AlbumLayout.MAX_ITEMS -> selected + item
                                else -> selected
                            }
                        }
                    }
                }
            }
        }
        if (selected.isNotEmpty() && captions) {
            MediaCaptionField(caption, { caption = it }, Modifier.padding(horizontal = 12.dp))
        }
        if (selected.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Chip(stringResource(R.string.media_gallery_hd), selected = quality == ImageSendQuality.HD, choice = true) {
                    quality = if (quality == ImageSendQuality.HD) ImageSendQuality.STANDARD else ImageSendQuality.HD
                }
                Text(
                    stringResource(
                        R.string.media_gallery_cost,
                        formatApproxBytes(cost.adaptiveBytes),
                        stringResource(cost.profile.label()),
                        formatApproxBytes(cost.hdBytes),
                    ),
                    style = AetherTheme.typography.telemetry,
                    color = AetherTheme.colors.inkSecondary,
                    modifier = Modifier.weight(1f),
                )
                Chip(stringResource(R.string.media_gallery_send, selected.size), selected = true) {
                    onSend(GallerySelection(selected.map { it.uri }.toImmutableList(), quality, caption.trim().ifEmpty { null }))
                }
            }
        }
    }
}

@Composable
private fun GalleryCell(item: GalleryItem, order: Int, thumbnails: ThumbnailLoader, onToggle: () -> Unit) {
    val colors = AetherTheme.colors
    val context = LocalContext.current
    val added = remember(item, context) {
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME
        DateUtils.formatDateTime(context, TimeUnit.SECONDS.toMillis(item.dateAddedSec), flags)
    }
    val label = if (item.isVideo) {
        stringResource(R.string.media_gallery_video, formatVoiceDuration(item.durationMs), added)
    } else {
        stringResource(R.string.media_gallery_photo, added)
    }
    Box(
        Modifier
            .aspectRatio(1f)
            .padding(1.dp)
            .selectable(selected = order >= 0, role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = label },
    ) {
        MediaThumbnail(item.uri, item.isVideo, thumbnails, Modifier.fillMaxSize(), maxEdge = THUMB_EDGE)
        if (item.isVideo) {
            Text(
                formatVoiceDuration(item.durationMs),
                style = AetherTheme.typography.caption,
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
            )
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(if (order >= 0) colors.accent else Color.Black.copy(alpha = UNSELECTED_ALPHA))
                .border(1.5.dp, Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (order >= 0) Text("${order + 1}", style = AetherTheme.typography.caption, color = colors.onAccent)
        }
    }
}

@Composable
private fun AccessPrompt(refused: Boolean, onAllow: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.media_gallery_allow), style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
        Box(Modifier.padding(top = 12.dp)) { Chip(stringResource(R.string.media_gallery_allow_button), selected = true, onClick = onAllow) }
        if (refused) OpenAppSettingsButton()
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, choice: Boolean = false, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Text(
        label,
        style = AetherTheme.typography.label,
        color = if (selected) colors.onAccent else colors.ink,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) colors.accent else colors.surfaceGlass)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (choice) this.selected = selected }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

private fun MediaNetworkProfile.label(): Int = when (this) {
    MediaNetworkProfile.OFFLINE -> R.string.media_gallery_net_offline
    MediaNetworkProfile.SURVIVAL_2G -> R.string.media_gallery_net_2g
    MediaNetworkProfile.CONSTRAINED_3G -> R.string.media_gallery_net_3g
    MediaNetworkProfile.STANDARD_4G -> R.string.media_gallery_net_4g
    MediaNetworkProfile.UNLIMITED_WIFI -> R.string.media_gallery_net_wifi
}

private val CELL = 104.dp
private const val THUMB_EDGE = 256
private const val PAGE_AHEAD = 12
private const val UNSELECTED_ALPHA = 0.25f
