package com.aether.core.media.sticker

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.rememberLottieComposition
import java.io.File
import java.io.IOException
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay

private sealed interface DrawerTab {
    data object Recents : DrawerTab

    data object Favorites : DrawerTab

    data class Pack(val id: String) : DrawerTab

    data object Gifs : DrawerTab
}

/**
 * Sticker & GIF drawer for the composer dock: Recent / Favorites / installed packs (WebP & Lottie, animated) and a
 * debounced, paginated GIF search through the privacy proxy. Long-press a sticker to (un)favourite it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StickerDrawer(
    state: StickerLibraryState,
    images: StickerImageLoader,
    gifs: GifSearchClient,
    onSticker: (Sticker) -> Unit,
    onToggleFavorite: (Sticker) -> Unit,
    onGif: (GifResult) -> Unit,
    onCreateFromPhoto: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf<DrawerTab>(DrawerTab.Recents) }
    Column(modifier.fillMaxWidth().background(AetherTheme.colors.surfaceElevated)) {
        Tabs(state, tab, gifs.isEnabled, onSelect = { tab = it }, onCreate = onCreateFromPhoto)
        when (val t = tab) {
            DrawerTab.Recents -> StickerGrid(state.recents, images, onSticker, onToggleFavorite)
            DrawerTab.Favorites -> StickerGrid(state.favorites, images, onSticker, onToggleFavorite)
            is DrawerTab.Pack -> StickerGrid(
                state.packs.firstOrNull { it.id == t.id }?.stickers ?: persistentListOf(),
                images,
                onSticker,
                onToggleFavorite,
            )
            DrawerTab.Gifs -> GifPane(gifs, images, onGif)
        }
    }
}

@Composable
private fun Tabs(state: StickerLibraryState, tab: DrawerTab, gifsEnabled: Boolean, onSelect: (DrawerTab) -> Unit, onCreate: () -> Unit) {
    LazyRow(contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        item { TabChip(stringResource(R.string.media_sticker_recents), tab == DrawerTab.Recents) { onSelect(DrawerTab.Recents) } }
        item { TabChip(stringResource(R.string.media_sticker_favorites), tab == DrawerTab.Favorites) { onSelect(DrawerTab.Favorites) } }
        if (gifsEnabled) item { TabChip(stringResource(R.string.media_sticker_gifs), tab == DrawerTab.Gifs) { onSelect(DrawerTab.Gifs) } }
        items(state.packs, key = { it.id }) { pack ->
            TabChip(pack.title, tab == DrawerTab.Pack(pack.id)) { onSelect(DrawerTab.Pack(pack.id)) }
        }
        item { TabChip(stringResource(R.string.media_sticker_create), false, onCreate) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerGrid(
    stickers: ImmutableList<Sticker>,
    images: StickerImageLoader,
    onSticker: (Sticker) -> Unit,
    onToggleFavorite: (Sticker) -> Unit,
) {
    if (stickers.isEmpty()) {
        Empty(stringResource(R.string.media_sticker_empty))
        return
    }
    val favoriteLabel = stringResource(R.string.media_sticker_favorite_toggle)
    val stickerLabel = stringResource(R.string.media_sticker)
    LazyVerticalGrid(GridCells.Adaptive(StickerCell), contentPadding = PaddingValues(8.dp)) {
        items(stickers, key = { it.id }) { sticker ->
            Box(
                Modifier
                    .aspectRatio(1f)
                    .padding(4.dp)
                    .semantics { contentDescription = sticker.emoji.ifEmpty { stickerLabel } }
                    .combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = favoriteLabel,
                        onLongClick = { onToggleFavorite(sticker) },
                        onClick = { onSticker(sticker) },
                    ),
            ) {
                StickerImage(sticker.file, sticker.format, images, Modifier.fillMaxSize())
            }
        }
    }
}

/** Renders a sticker file: Lottie JSON via lottie-compose, WebP (static/animated) via Coil. */
@Composable
fun StickerImage(file: File, format: StickerFormat, images: StickerImageLoader, modifier: Modifier = Modifier) {
    when (format) {
        StickerFormat.LOTTIE -> {
            val composition by rememberLottieComposition(LottieCompositionSpec.File(file.absolutePath))
            LottieAnimation(composition, iterations = LottieConstants.IterateForever, modifier = modifier)
        }
        StickerFormat.WEBP -> AsyncImage(model = file, contentDescription = null, imageLoader = images.loader, modifier = modifier)
    }
}

@Composable
private fun GifPane(gifs: GifSearchClient, images: StickerImageLoader, onGif: (GifResult) -> Unit) {
    if (!gifs.isEnabled) {
        Empty(stringResource(R.string.media_sticker_gifs_disabled))
        return
    }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<ImmutableList<GifResult>>(persistentListOf()) }
    var next by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    val gifLabel = stringResource(R.string.media_trim_gif)
    suspend fun load(reset: Boolean) {
        loading = true
        failed = false
        try {
            val page = if (query.isBlank()) gifs.featured(if (reset) null else next) else gifs.search(query, if (reset) null else next)
            results = (if (reset) page.results else results + page.results).toImmutableList()
            next = page.next
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "gif search failed" }
            failed = true
        } finally {
            loading = false
        }
    }
    LaunchedEffect(query) {
        delay(SEARCH_DEBOUNCE_MS)
        load(reset = true)
    }
    val nearEnd by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= results.size - LOAD_AHEAD } }
    LaunchedEffect(nearEnd, next) { if (nearEnd && next != null && !loading) load(reset = false) }

    Column {
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            textStyle = TextStyle(color = AetherTheme.colors.ink),
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
                .background(AetherTheme.colors.surfaceGlass, RoundedCornerShape(18.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            decorationBox = { inner ->
                if (query.isEmpty()) Text(stringResource(R.string.media_sticker_search_gifs), color = AetherTheme.colors.inkTertiary)
                inner()
            },
        )
        if (results.isEmpty() && !loading) {
            Empty(stringResource(if (failed) R.string.media_sticker_gifs_failed else R.string.media_sticker_gifs_none))
        }
        LazyVerticalGrid(GridCells.Adaptive(GifCell), state = grid, contentPadding = PaddingValues(8.dp)) {
            items(results, key = { it.id }) { gif ->
                val preview by produceState<File?>(null, gif.previewUrl) {
                    value = try {
                        gifs.preview(gif)
                    } catch (e: IOException) {
                        SafeLogger.d(TAG) { "preview failed: ${e.javaClass.simpleName}" }
                        null
                    }
                }
                val ratio = if (gif.previewHeight > 0) gif.previewWidth.toFloat() / gif.previewHeight else 1f
                Box(
                    Modifier
                        .padding(2.dp)
                        .aspectRatio(ratio.coerceIn(MIN_RATIO, MAX_RATIO))
                        .clip(RoundedCornerShape(6.dp))
                        .background(AetherTheme.colors.surfaceGlass)
                        .semantics { contentDescription = gif.description.ifBlank { gifLabel } }
                        .clickable(role = Role.Button) { onGif(gif) },
                ) {
                    preview?.let { file ->
                        AsyncImage(file, contentDescription = null, imageLoader = images.loader, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Text(
        label,
        style = AetherTheme.typography.label,
        color = if (selected) colors.onAccent else colors.ink,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) colors.accent else colors.surfaceGlass)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
    }
}

private const val TAG = "StickerDrawer"
private const val SEARCH_DEBOUNCE_MS = 300L
private const val LOAD_AHEAD = 6
private const val MIN_RATIO = 0.5f
private const val MAX_RATIO = 2f
private val StickerCell = 72.dp
private val GifCell = 110.dp
