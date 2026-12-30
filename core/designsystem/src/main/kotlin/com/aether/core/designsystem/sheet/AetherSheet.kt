package com.aether.core.designsystem.sheet

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.persistentListOf

/** A bottom sheet driven by a boolean: it springs in when [visible] turns true and out when it turns false. */
@Composable
fun AetherSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    detent: SheetDetent = SheetDetent.Half,
    content: @Composable ColumnScope.() -> Unit,
) {
    val state = rememberAetherSheetState(
        initial = SheetDetent.Hidden,
        detents = persistentListOf(SheetDetent.Hidden, SheetDetent.Half, SheetDetent.Expanded),
    )
    val motion = AetherTheme.motion
    LaunchedEffect(visible) { state.animateTo(if (visible) detent else SheetDetent.Hidden, motion.sheetDetent()) }
    AetherBottomSheet(state = state, onDismissRequest = onDismiss, modifier = modifier) { content() }
}

/** What a sheet is about. */
@Composable
fun SheetTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = AetherTheme.typography.title,
        color = AetherTheme.colors.ink,
        modifier = modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() },
    )
}
