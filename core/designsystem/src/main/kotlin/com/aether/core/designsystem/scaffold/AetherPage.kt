package com.aether.core.designsystem.scaffold

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherHeader

/**
 * The plain page of the app: a floating header over one scrolling list. Every place below the home screen is built
 * on it, so the way back and the name of the place never move.
 *
 * @param below sits under the header and stays there while the list scrolls, for a search field or filters
 */
@Composable
fun AetherPage(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    listState: LazyListState = rememberLazyListState(),
    listModifier: Modifier = Modifier,
    backModifier: Modifier = Modifier,
    spacing: Dp = 0.dp,
    actions: @Composable RowScope.() -> Unit = {},
    below: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    overlay: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    AetherScaffold(
        modifier = modifier,
        topBar = {
            Column {
                AetherHeader(title, onBack = onBack, subtitle = subtitle, backModifier = backModifier, actions = actions)
                below()
            }
        },
        bottomBar = bottomBar,
        overlay = overlay,
    ) { insets ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().then(listModifier),
            contentPadding = insets.grown(),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/** [this] with a little air under the header and above the bottom edge. */
@Composable
private fun PaddingValues.grown(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction),
        top = calculateTopPadding() + 8.dp,
        end = calculateEndPadding(direction),
        bottom = calculateBottomPadding() + 28.dp,
    )
}
