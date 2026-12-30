package com.aether.core.designsystem.controls

import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import java.text.NumberFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** Where a row of a drum sits once the flat list is wrapped around a cylinder. */
object DrumMath {
    private const val STEP_DEGREES = 21f

    /** The angle of a row that is [rows] away from the middle. */
    fun angle(rows: Float): Float = (rows * STEP_DEGREES).coerceIn(-88f, 88f)

    /** How far the row has to move so that it lies on the cylinder, in row heights. */
    fun shift(rows: Float): Float {
        val step = STEP_DEGREES * PI.toFloat() / 180f
        return sin(angle(rows) * PI.toFloat() / 180f) / step - rows
    }

    /** What is left of a row's strength as it turns away. */
    fun presence(rows: Float): Float = cos(angle(rows) * PI.toFloat() / 180f).let { it * it }

    /** The first row at or after the middle of an endless list of [cycles] turns that shows [index]. */
    fun start(index: Int, count: Int, cycles: Int): Int = (cycles / 2) * count + index
}

/** A cylinder to spin: rows bend away over its edge and every one that passes clicks. */
@Composable
fun AetherDrum(
    index: Int,
    count: Int,
    onIndexChange: (Int) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    endless: Boolean = false,
    row: (Int) -> String,
) {
    val cycles = if (endless) CYCLES else 1
    val state = rememberLazyListState(DrumMath.start(index, count, cycles))
    val centre by remember(state) { derivedStateOf { state.centre() } }
    val current by rememberUpdatedState(onIndexChange)
    val shown by rememberUpdatedState(index)
    val haptics = AetherTheme.haptics
    val sounds = AetherTheme.soundEffects
    LaunchedEffect(state, count) {
        snapshotFlow { centre }.distinctUntilChanged().drop(1).collect { at ->
            if (state.isScrollInProgress) {
                haptics.perform(HapticEvent.Detent)
                sounds.play(TactileSound.Detent)
            }
            if (at % count != shown) current(at % count)
        }
    }
    LaunchedEffect(index) { if (centre % count != index) state.scrollToItem(centre - centre % count + index) }
    val scope = rememberCoroutineScope()
    val colors = AetherTheme.colors
    Box(
        modifier.height(ROW * ROWS).clearAndSetSemantics {
            contentDescription = label
            stateDescription = row(index)
            progressBarRangeInfo = ProgressBarRangeInfo(
                index.toFloat(),
                0f..(count - 1).coerceAtLeast(1).toFloat(),
                (count - 2).coerceAtLeast(0),
            )
            setProgress { target ->
                val to = target.roundToInt().coerceIn(0, count - 1)
                scope.launch { state.scrollToItem(centre - centre % count + to) }
                current(to)
                true
            }
        },
    ) {
        LazyColumn(
            state = state,
            flingBehavior = rememberSnapFlingBehavior(state),
            contentPadding = PaddingValues(vertical = ROW * (ROWS / 2)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(count * cycles) { at ->
                Text(
                    row(at % count),
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ROW)
                        .graphicsLayer {
                            val away = state.away(at)
                            rotationX = -DrumMath.angle(away)
                            translationY = DrumMath.shift(away) * ROW.toPx()
                            alpha = DrumMath.presence(away)
                            cameraDistance = CAMERA
                        },
                )
            }
        }
    }
}

/** Distance of row [at] from the middle of the drum, in rows. */
private fun LazyListState.away(at: Int): Float {
    val info = layoutInfo.visibleItemsInfo.firstOrNull { it.index == at } ?: return FAR
    val middle = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
    return (info.offset + info.size / 2f - middle) / info.size.coerceAtLeast(1)
}

private fun LazyListState.centre(): Int {
    val middle = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
    return layoutInfo.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) }?.index ?: firstVisibleItemIndex
}

/** Drums side by side on one pillow: the day, the hour and the minute. Without a [time] there is only the day. */
@Composable
fun AetherMomentDrums(
    day: LocalDate,
    time: LocalTime?,
    onChange: (LocalDate, LocalTime?) -> Unit,
    modifier: Modifier = Modifier,
    first: LocalDate = LocalDate.now(),
    days: Int = 14,
) {
    val locale = LocalConfiguration.current.locales[0]
    val dayFormat = remember(locale) { DateTimeFormatter.ofPattern("EEE d MMM", locale) }
    val digits = remember(locale) { NumberFormat.getIntegerInstance(locale).apply { minimumIntegerDigits = 2 } }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Spacer(Modifier.fillMaxWidth().height(ROW + 8.dp).matter(AetherTheme.matter.control, MatterShape.Capsule))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            AetherDrum(
                index = (day.toEpochDay() - first.toEpochDay()).toInt().coerceIn(0, days - 1),
                count = days,
                onIndexChange = { onChange(first.plusDays(it.toLong()), time) },
                label = stringResource(R.string.aether_drum_day),
                modifier = Modifier.weight(2.2f),
            ) { dayFormat.format(first.plusDays(it.toLong())) }
            if (time == null) return@Row
            AetherDrum(
                index = time.hour,
                count = HOURS,
                onIndexChange = { onChange(day, time.withHour(it)) },
                label = stringResource(R.string.aether_drum_hour),
                modifier = Modifier.weight(1f),
                endless = true,
            ) { digits.format(it) }
            AetherDrum(
                index = time.minute,
                count = MINUTES,
                onIndexChange = { onChange(day, time.withMinute(it)) },
                label = stringResource(R.string.aether_drum_minute),
                modifier = Modifier.weight(1f),
                endless = true,
            ) { digits.format(it) }
        }
    }
}

private val ROW = 46.dp
private const val ROWS = 5
private const val CYCLES = 200
private const val HOURS = 24
private const val MINUTES = 60
private const val FAR = 9f
private const val CAMERA = 14f
