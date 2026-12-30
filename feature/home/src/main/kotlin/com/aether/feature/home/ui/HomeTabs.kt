package com.aether.feature.home.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.feature.home.R
import com.aether.feature.home.model.FolderUi
import com.aether.feature.home.model.HomeTab
import kotlinx.collections.immutable.ImmutableList

/**
 * The folders as words in a row; the open one sits in a capsule of your own matter. A long press edits a folder you
 * made. To TalkBack they are tabs with a selected state and a labelled long click.
 */
@Composable
internal fun HomeTabs(
    selected: HomeTab,
    folders: ImmutableList<FolderUi>,
    events: HomeEvents,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .height(tabsHeight())
            .horizontalScroll(rememberScrollState())
            .selectableGroup()
            .padding(horizontal = 8.dp)
            .testTag(HomeTestTags.TABS),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HomeTab.BUILT_IN.forEach { tab ->
            Tab(builtInLabel(tab), selected == tab, HomeTestTags.tab(tab.key)) { events.onSelectTab(tab) }
        }
        folders.forEach { folder ->
            val tab = HomeTab.Folder(folder.id)
            Tab(
                label = listOfNotNull(folder.emoji, folder.name).joinToString(" "),
                selected = selected == tab,
                tag = HomeTestTags.tab(tab.key),
                onLongClick = { events.onEditFolder(folder.id) },
                longClickLabel = stringResource(R.string.home_folder_edit),
            ) { events.onSelectTab(tab) }
        }
        Tab(
            label = stringResource(R.string.home_tab_vault),
            selected = selected == HomeTab.Vault,
            tag = HomeTestTags.tab(HomeTab.Vault.key),
            icon = AetherIcon.Lock.image,
        ) { events.onSelectTab(HomeTab.Vault) }
        AetherChip(
            label = stringResource(R.string.home_folder_new),
            selected = false,
            onClick = events.onNewFolder,
            icon = AetherIcon.Add.image,
            bare = true,
            role = Role.Button,
            modifier = Modifier.testTag(HomeTestTags.NEW_FOLDER),
        )
    }
}

@Composable
private fun builtInLabel(tab: HomeTab): String = stringResource(
    when (tab) {
        HomeTab.Unread -> R.string.home_tab_unread
        HomeTab.Personal -> R.string.home_tab_personal
        HomeTab.Groups -> R.string.home_tab_groups
        HomeTab.Channels -> R.string.home_tab_channels
        else -> R.string.home_tab_all
    },
)

@Composable
private fun Tab(
    label: String,
    selected: Boolean,
    tag: String,
    icon: ImageVector? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    onClick: () -> Unit,
) {
    val bringIntoView = remember { BringIntoViewRequester() }
    if (selected) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            bringIntoView.bringIntoView()
        }
    }
    Box(Modifier.bringIntoViewRequester(bringIntoView).padding(horizontal = 6.dp)) {
        AetherChip(
            label = label,
            selected = selected,
            onClick = onClick,
            icon = icon,
            bare = true,
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel,
            modifier = Modifier.testTag(tag),
        )
    }
}

/** Height of the folder row; grows with the font scale so large text is never clipped. */
@Composable
internal fun tabsHeight(): Dp = TABS_HEIGHT + TABS_GROWTH * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)

private val TABS_HEIGHT = 54.dp
private val TABS_GROWTH = 28.dp
