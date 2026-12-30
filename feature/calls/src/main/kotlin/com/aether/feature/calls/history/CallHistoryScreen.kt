package com.aether.feature.calls.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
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

/** The calls tab: who, how it went and when, with one bubble per row to call back. */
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
    val empty = calls.itemCount == 0
    AetherPage(
        title = stringResource(R.string.history_title),
        modifier = modifier,
        onBack = onBack,
        listModifier = if (empty) Modifier else Modifier.testTag(HistoryTestTags.LIST),
        actions = {
            AetherPebble(
                onClick = onNewLink,
                contentDescription = stringResource(R.string.call_link_new),
                modifier = Modifier.testTag(HistoryTestTags.NEW_LINK),
            ) { Icon(AetherIcon.Link.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
        },
        below = {
            Column {
                if (banner != null) {
                    OngoingCallBar(
                        model = banner,
                        onClick = { onOpenCall(banner.callId) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag(HistoryTestTags.BANNER),
                    )
                }
                FilterRow(filter, unreadMissed, onFilter)
            }
        },
    ) {
        item(key = "full-screen-calls") { FullScreenCallsCard(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) }
        if (empty) {
            item(key = "empty") {
                EmptyState(
                    icon = AetherIcon.Calls.image,
                    title = stringResource(if (filter == HistoryFilter.MISSED) R.string.history_empty_missed else R.string.history_empty),
                    modifier = Modifier.padding(top = 60.dp).testTag(HistoryTestTags.EMPTY),
                )
            }
        }
        items(count = calls.itemCount, key = calls.itemKey { it.id }) { index ->
            calls[index]?.let { HistoryRow(it, onCallBack) }
        }
    }
}

@Composable
private fun FilterRow(filter: HistoryFilter, unreadMissed: Int, onFilter: (HistoryFilter) -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AetherChip(
            label = stringResource(R.string.history_filter_all),
            selected = filter == HistoryFilter.ALL,
            onClick = { onFilter(HistoryFilter.ALL) },
            bare = true,
            modifier = Modifier.testTag(HistoryTestTags.FILTER_ALL),
        )
        AetherChip(
            label = if (unreadMissed > 0) {
                stringResource(R.string.history_filter_missed_count, unreadMissed)
            } else {
                stringResource(R.string.history_filter_missed)
            },
            selected = filter == HistoryFilter.MISSED,
            onClick = { onFilter(HistoryFilter.MISSED) },
            bare = true,
            modifier = Modifier.testTag(HistoryTestTags.FILTER_MISSED),
        )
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
            .heightIn(min = 76.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(HistoryTestTags.row(row.id))
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AetherAvatar(AvatarUiModel(id = row.avatarSeed, displayName = name), size = 54.dp, contentDescription = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    name,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = if (row.missed) colors.error else colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).alignByBaseline(),
                )
                Text(
                    row.timeLabel,
                    style = AetherTheme.typography.timestamp,
                    color = colors.inkTertiary,
                    modifier = Modifier.alignByBaseline(),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(
                    when {
                        row.missed -> AetherIcon.CallMissed.image
                        row.incoming -> AetherIcon.CallIn.image
                        else -> AetherIcon.CallOut.image
                    },
                    contentDescription = null,
                    tint = if (row.missed) colors.error else colors.inkSecondary,
                    modifier = Modifier.size(15.dp),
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
        if (row.canCallBack) {
            AetherPebble(
                onClick = { onCallBack(row) },
                contentDescription = stringResource(R.string.history_call_back, name),
                size = 48.dp,
                haptic = HapticEvent.PrimaryTap,
                modifier = Modifier.testTag(HistoryTestTags.callBack(row.id)),
            ) {
                Icon(
                    (if (row.video) AetherIcon.VideoOn else AetherIcon.Calls).image,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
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
