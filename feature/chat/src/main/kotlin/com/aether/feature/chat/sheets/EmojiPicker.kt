package com.aether.feature.chat.sheets

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.emoji.Emoji
import com.aether.feature.chat.emoji.EmojiCatalog
import com.aether.feature.chat.emoji.EmojiCategory
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.launch

/** Grid rows of the picker: section headers, then glyphs. */
private sealed interface PickerCell {
    data class Header(val label: Int) : PickerCell

    data class Glyph(val glyph: String, val name: String) : PickerCell
}

/**
 * Phase 094 — full searchable Unicode emoji picker: search over CLDR names/keywords, recently used row, category
 * tabs that scroll to their section. Tap picks; long-press offers "set as double-tap reaction" via [onLongPick].
 * Used both for reactions ("More reactions") and the composer drawer.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EmojiPicker(
    catalog: EmojiCatalog?,
    recents: ImmutableList<String>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLongPick: ((String) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val colors = AetherTheme.colors
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val cells = remember(catalog, recents, query) { cellsOf(catalog, recents, query) }
    Column(modifier.fillMaxSize()) {
        AetherTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.chat_emoji_search),
            leading = { Icon(AetherIcon.Search.image, contentDescription = null, modifier = Modifier.size(20.dp)) },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("emoji-search"),
        )
        if (query.isBlank()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                EmojiCategory.entries.forEach { category ->
                    val label = stringResource(category.label)
                    Text(
                        category.representative,
                        fontSize = 20.sp,
                        modifier = Modifier
                            .weight(1f)
                            .squish(give = Give.Soft)
                            .combinedClickable(role = Role.Tab, onClick = {
                                val index = cells.indexOfFirst { it is PickerCell.Header && it.label == category.label }
                                if (index >= 0) scope.launch { grid.animateScrollToItem(index) }
                            })
                            .semantics { contentDescription = label }
                            .padding(vertical = 8.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
        if (catalog != null && query.isNotBlank() && cells.isEmpty()) {
            Text(
                stringResource(R.string.chat_emoji_no_results),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(20.dp),
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(48.dp),
            state = grid,
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp).testTag("emoji-grid"),
        ) {
            items(
                cells,
                span = { if (it is PickerCell.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                contentType = { if (it is PickerCell.Header) 0 else 1 },
            ) { cell ->
                when (cell) {
                    is PickerCell.Header -> Text(
                        stringResource(cell.label),
                        style = AetherTheme.typography.labelSmall,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                    is PickerCell.Glyph -> GlyphCell(cell, onPick, onLongPick)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GlyphCell(cell: PickerCell.Glyph, onPick: (String) -> Unit, onLongPick: ((String) -> Unit)?) {
    val setQuick = stringResource(R.string.chat_emoji_set_quick, cell.glyph)
    Box(
        Modifier
            .aspectRatio(1f)
            .squish(give = Give.Soft)
            .combinedClickable(
                role = Role.Button,
                onClick = { onPick(cell.glyph) },
                onLongClick = onLongPick?.let { { it(cell.glyph) } },
            )
            .semantics {
                contentDescription = cell.name.ifEmpty { cell.glyph }
                if (onLongPick != null) {
                    onLongClick(setQuick) {
                        onLongPick(cell.glyph)
                        true
                    }
                }
            }
            .testTag("emoji-${cell.glyph}"),
        contentAlignment = Alignment.Center,
    ) {
        Text(cell.glyph, fontSize = 29.sp)
    }
}

private fun cellsOf(catalog: EmojiCatalog?, recents: List<String>, query: String): List<PickerCell> {
    if (query.isNotBlank()) return catalog?.search(query).orEmpty().map { it.toCell() }
    return buildList {
        if (recents.isNotEmpty()) {
            add(PickerCell.Header(R.string.chat_emoji_recent))
            recents.forEach { add(PickerCell.Glyph(it, "")) }
        }
        if (catalog != null) {
            EmojiCategory.entries.forEach { category ->
                add(PickerCell.Header(category.label))
                catalog.category(category).forEach { add(it.toCell()) }
            }
        }
    }
}

private fun Emoji.toCell() = PickerCell.Glyph(glyph, name)
