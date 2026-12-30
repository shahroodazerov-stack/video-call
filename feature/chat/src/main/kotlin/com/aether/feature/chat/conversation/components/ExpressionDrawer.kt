package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherChip
import com.aether.feature.chat.R

/**
 * The composer drawer: emoji, plus a "Stickers & GIFs" tab when the screen supplies [stickers]. The tab is kept across
 * openings and configuration changes, so the drawer reopens where the user left it.
 */
@Composable
fun ExpressionDrawer(stickers: (@Composable () -> Unit)?, modifier: Modifier = Modifier, emoji: @Composable () -> Unit) {
    if (stickers == null) {
        Box(modifier.fillMaxSize()) { emoji() }
        return
    }
    var showStickers by rememberSaveable { mutableStateOf(false) }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            DrawerTab(stringResource(R.string.chat_drawer_emoji), selected = !showStickers, tag = "drawer-emoji") { showStickers = false }
            DrawerTab(stringResource(R.string.chat_drawer_stickers), selected = showStickers, tag = "drawer-stickers") {
                showStickers = true
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { if (showStickers) stickers() else emoji() }
    }
}

@Composable
private fun DrawerTab(label: String, selected: Boolean, tag: String, onClick: () -> Unit) =
    AetherChip(label, selected, onClick, Modifier.testTag(tag), bare = true)
