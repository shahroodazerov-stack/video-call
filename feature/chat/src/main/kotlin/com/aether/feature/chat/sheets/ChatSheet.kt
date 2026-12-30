package com.aether.feature.chat.sheets

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherMomentDrums
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.collections.immutable.persistentListOf

/** A bottom sheet driven by a boolean: animates in when [visible] turns true and out when it turns false. */
@Composable
fun ChatSheet(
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

@Composable
fun SheetTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = AetherTheme.typography.title,
        color = AetherTheme.colors.ink,
        modifier = modifier.padding(horizontal = 20.dp, vertical = 8.dp),
    )
}

/** One thing to do in a sheet. */
@Composable
fun SheetRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    tag: String? = null,
    subtitle: String? = null,
) {
    val colors = AetherTheme.colors
    AetherRow(
        title = label,
        subtitle = subtitle,
        onClick = onClick,
        titleColor = if (destructive) colors.error else colors.ink,
        leading = { IconBead(icon, tint = if (destructive) colors.error else colors.onControl) },
        modifier = modifier.then(if (tag != null) Modifier.testTag(tag) else Modifier),
    )
}

/** The one thing a composer sheet leads to. */
@Composable
fun SheetButton(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AetherButton(label, onClick, modifier.padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth(), enabled = enabled)
}

/** Pure date/time arithmetic of the custom reminder and scheduled-send pickers (Phases 097 / 104). */
object ScheduleMath {
    /** Days offered by the picker: today and the next [DAYS_AHEAD] days. */
    const val DAYS_AHEAD = 13

    fun days(today: LocalDate): List<LocalDate> = (0..DAYS_AHEAD).map { today.plusDays(it.toLong()) }

    fun combine(
        day: LocalDate,
        hour: Int,
        minute: Int,
        zone: ZoneId,
    ): Instant = day.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant()

    /** Must be at least a minute in the future. */
    fun isValid(at: Instant, now: Instant): Boolean = at.isAfter(now.plusSeconds(MIN_LEAD_SECONDS))

    /** Default suggestion: the next full hour that is at least [MIN_LEAD_SECONDS] away. */
    fun suggestion(now: Instant, zone: ZoneId): Instant {
        val local = now.atZone(zone).plusHours(1).withMinute(0).withSecond(0).withNano(0)
        return local.toInstant()
    }

    private const val MIN_LEAD_SECONDS = 59L
}

/** Three drums to spin to a moment; [onConfirm] receives an instant validated to be in the future. */
@Composable
fun DateTimePicker(confirmLabel: String, now: () -> Instant, onConfirm: (Instant) -> Unit, modifier: Modifier = Modifier) {
    val zone = remember { ZoneId.systemDefault() }
    val start = remember { ScheduleMath.suggestion(now(), zone).atZone(zone) }
    val today = remember { now().atZone(zone).toLocalDate() }
    var epochDay by rememberSaveable { mutableLongStateOf(start.toLocalDate().toEpochDay()) }
    var minuteOfDay by rememberSaveable { mutableIntStateOf(start.hour * MINUTES_PER_HOUR + start.minute) }
    val time = LocalTime.of(minuteOfDay / MINUTES_PER_HOUR, minuteOfDay % MINUTES_PER_HOUR)
    val day = LocalDate.ofEpochDay(epochDay)
    Column(modifier.fillMaxWidth()) {
        AetherMomentDrums(
            day = day,
            time = time,
            onChange = { newDay, newTime ->
                epochDay = newDay.toEpochDay()
                minuteOfDay = newTime.hour * MINUTES_PER_HOUR + newTime.minute
            },
            first = today,
            days = ScheduleMath.DAYS_AHEAD + 1,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        val at = ScheduleMath.combine(day, time.hour, time.minute, zone)
        SheetButton(
            confirmLabel,
            enabled = ScheduleMath.isValid(at, now()),
            onClick = { onConfirm(at) },
            modifier = Modifier.testTag("pick-confirm"),
        )
    }
}

private const val MINUTES_PER_HOUR = 60
