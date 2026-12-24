package com.aether.feature.calls.history

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.aether.core.database.model.CallOutcome
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.history.CallQualityGrade
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.feature.calls.R
import com.aether.feature.calls.permission.FullScreenCallsCard
import com.aether.feature.calls.ui.OngoingCallBar

object HistoryTestTags {
    const val LIST = "history-list"
    const val FILTER_ALL = "history-filter-all"
    const val FILTER_MISSED = "history-filter-missed"
    const val EMPTY = "history-empty"
    const val BANNER = "history-banner"
    const val NEW_LINK = "history-new-link"

    fun row(id: String) = "history-row-$id"
    fun callBack(id: String) = "history-call-back-$id"
}

@Composable
fun CallHistoryRoute(
    onOpenCall: (String) -> Unit,
    onNewLink: () -> Unit,
    onBack: (() -> Unit)?,
    viewModel: CallHistoryViewModel = hiltViewModel(),
) {
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val unread by viewModel.unreadMissed.collectAsStateWithLifecycle()
    val banner by viewModel.banner.collectAsStateWithLifecycle()
    val calls = viewModel.calls.collectAsLazyPagingItems()
    LaunchedEffect(viewModel) { viewModel.openCallEvents.collect(onOpenCall) }
    CallHistoryScreen(
        filter = filter,
        unreadMissed = unread,
        calls = calls,
        banner = banner,
        onFilter = viewModel::setFilter,
        onCallBack = viewModel::callBack,
        onOpenCall = onOpenCall,
        onBack = onBack,
        onNewLink = onNewLink,
    )
}

/** Calls tab (Phase 159): All / Missed filter, rich rows with quality summary, 1-tap call-back. */
@Composable
fun CallHistoryScreen(
    filter: HistoryFilter,
    unreadMissed: Int,
    calls: LazyPagingItems<CallHistoryRowUi>,
    banner: CallBannerModel?,
    onFilter: (HistoryFilter) -> Unit,
    onCallBack: (CallHistoryRowUi) -> Unit,
    onOpenCall: (String) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onNewLink: () -> Unit = {},
) {
    AetherScaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { HistoryTopBar(onBack, onNewLink) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (banner != null) {
                OngoingCallBar(
                    model = banner,
                    onClick = { onOpenCall(banner.callId) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag(HistoryTestTags.BANNER),
                )
            }
            FullScreenCallsCard(Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            FilterRow(filter, unreadMissed, onFilter)
            if (calls.itemCount == 0) {
                Box(Modifier.fillMaxSize().testTag(HistoryTestTags.EMPTY), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(if (filter == HistoryFilter.MISSED) R.string.history_empty_missed else R.string.history_empty),
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.inkSecondary,
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize().testTag(HistoryTestTags.LIST), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(count = calls.itemCount, key = calls.itemKey { it.id }) { index ->
                        calls[index]?.let { HistoryRow(it, onCallBack) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTopBar(onBack: (() -> Unit)?, onNewLink: () -> Unit) {
    AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), shape = RoundedCornerShape(28.dp)) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.history_back), tint = AetherTheme.colors.ink)
                }
            }
            Text(
                stringResource(R.string.history_title),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp).semantics { heading() },
            )
            IconButton(onClick = onNewLink, modifier = Modifier.testTag(HistoryTestTags.NEW_LINK)) {
                Icon(Icons.Rounded.AddLink, stringResource(R.string.call_link_new), tint = AetherTheme.colors.ink)
            }
        }
    }
}

@Composable
private fun FilterRow(filter: HistoryFilter, unreadMissed: Int, onFilter: (HistoryFilter) -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(stringResource(R.string.history_filter_all), filter == HistoryFilter.ALL, 0, HistoryTestTags.FILTER_ALL) {
            onFilter(HistoryFilter.ALL)
        }
        val missedLabel = stringResource(R.string.history_filter_missed)
        FilterChip(missedLabel, filter == HistoryFilter.MISSED, unreadMissed, HistoryTestTags.FILTER_MISSED) {
            onFilter(HistoryFilter.MISSED)
        }
    }
}

@Composable
private fun FilterChip(label: String, selected: Boolean, badge: Int, tag: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) colors.accent else colors.surfaceElevated)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, style = AetherTheme.typography.label, color = if (selected) colors.onAccent else colors.ink)
        if (badge > 0) {
            Box(
                Modifier.clip(RoundedCornerShape(10.dp)).background(colors.error).padding(horizontal = 6.dp, vertical = 1.dp),
            ) { Text(badge.toString(), style = AetherTheme.typography.labelSmall, color = colors.onError) }
        }
    }
}

@Composable
private fun HistoryRow(row: CallHistoryRowUi, onCallBack: (CallHistoryRowUi) -> Unit) {
    val colors = AetherTheme.colors
    val name = row.name ?: stringResource(if (row.group) R.string.history_group_call else R.string.history_unknown_caller)
    val details = buildList {
        add(stringResource(outcomeLabel(row)))
        add(stringResource(if (row.video) R.string.history_video else R.string.history_voice))
        row.duration?.let(::add)
        row.quality?.let { add(stringResource(qualityLabel(it))) }
    }.joinToString(" · ")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(HistoryTestTags.row(row.id))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AetherAvatar(AvatarUiModel(id = row.avatarSeed, displayName = name), size = 48.dp, contentDescription = null)
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = AetherTheme.typography.bodyEmphasis,
                color = if (row.missed) colors.error else colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(
                    when {
                        row.missed -> Icons.AutoMirrored.Rounded.CallMissed
                        row.incoming -> Icons.AutoMirrored.Rounded.CallReceived
                        else -> Icons.AutoMirrored.Rounded.CallMade
                    },
                    contentDescription = null,
                    tint = if (row.missed) colors.error else colors.inkSecondary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    details,
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(row.timeLabel, style = AetherTheme.typography.timestamp, color = colors.inkTertiary)
        if (row.canCallBack) {
            IconButton(onClick = { onCallBack(row) }, modifier = Modifier.testTag(HistoryTestTags.callBack(row.id))) {
                Icon(
                    AetherIcons.vector(if (row.video) AetherIcon.VideoOn else AetherIcon.Calls),
                    contentDescription = stringResource(R.string.history_call_back, name),
                    tint = colors.accent,
                )
            }
        }
    }
}

private fun outcomeLabel(row: CallHistoryRowUi): Int = when (row.outcome) {
    CallOutcome.MISSED -> R.string.history_missed
    CallOutcome.SILENCED -> R.string.history_silenced
    CallOutcome.DECLINED -> R.string.history_declined
    CallOutcome.BUSY -> R.string.history_busy
    CallOutcome.CANCELLED -> R.string.history_cancelled
    CallOutcome.FAILED -> R.string.history_failed
    CallOutcome.ANSWERED, CallOutcome.UNKNOWN -> if (row.incoming) R.string.history_incoming else R.string.history_outgoing
}

private fun qualityLabel(grade: CallQualityGrade): Int = when (grade) {
    CallQualityGrade.EXCELLENT -> R.string.history_quality_excellent
    CallQualityGrade.GOOD -> R.string.history_quality_good
    CallQualityGrade.FAIR -> R.string.history_quality_fair
    CallQualityGrade.POOR -> R.string.history_quality_poor
}
