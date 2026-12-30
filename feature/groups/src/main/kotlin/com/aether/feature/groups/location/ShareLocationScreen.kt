package com.aether.feature.groups.location

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.location.AndroidLocationSource
import com.aether.core.sync.location.LiveDuration
import com.aether.core.sync.location.MapProjection
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageMargin
import java.util.Locale
import kotlin.math.floor
import kotlin.math.tanh

@Composable
fun ShareLocationRoute(onBack: () -> Unit, viewModel: ShareLocationViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        viewModel.onPermissionResult(result.values.any { it })
    }
    LaunchedEffect(viewModel) { viewModel.sent.collect { onBack() } }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    ShareLocationScreen(
        state = state,
        actions = viewModel,
        onBack = onBack,
        snackbar = snackbar,
        onRequestPermission = { permission.launch(AndroidLocationSource.PERMISSIONS.toTypedArray()) },
    )
}

@Composable
fun ShareLocationScreen(
    state: ShareLocationUiState,
    actions: ShareLocationActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    onRequestPermission: () -> Unit,
) {
    AetherPage(
        title = stringResource(R.string.groups_location_title),
        onBack = onBack,
        actions = {
            if (state.permissionGranted) {
                AetherPebble(
                    onClick = actions::onRefresh,
                    contentDescription = stringResource(R.string.groups_location_refresh),
                    modifier = Modifier.testTag(LocationTags.REFRESH),
                ) { Icon(AetherIcon.Crosshair.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
            }
        },
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        if (!state.permissionGranted) {
            item(key = "allow") {
                EmptyState(
                    icon = AetherIcon.Location.image,
                    title = stringResource(R.string.groups_location_map),
                    body = stringResource(R.string.groups_location_allow_hint),
                    actionLabel = stringResource(R.string.groups_location_allow),
                    onAction = onRequestPermission,
                    actionModifier = Modifier.testTag(LocationTags.ALLOW),
                    modifier = Modifier.padding(top = 60.dp),
                )
            }
            return@AetherPage
        }
        item(key = "map") {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                MapGlobe(state.position)
                Text(
                    state.position?.let { coordinates(it) } ?: stringResource(R.string.groups_location_locating),
                    style = AetherTheme.typography.label,
                    color = AetherTheme.colors.inkSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(LocationTags.COORDINATES),
                )
            }
        }
        item(key = "pin") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AetherTextField(
                    state.label,
                    actions::onLabel,
                    label = stringResource(R.string.groups_location_label),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin).testTag(LocationTags.LABEL),
                )
                PageButton(
                    text = stringResource(R.string.groups_location_send_pin),
                    onClick = actions::onSendPin,
                    enabled = state.position != null,
                    busy = state.working,
                    modifier = Modifier.testTag(LocationTags.SEND_PIN),
                )
            }
        }
        item(key = "live") { LiveLocation(state, actions) }
    }
}

@Composable
private fun LiveLocation(state: ShareLocationUiState, actions: ShareLocationActions) {
    Column {
        SectionTitle(stringResource(R.string.groups_location_live))
        if (state.liveUntil != null) {
            GroupsRow(
                title = stringResource(R.string.groups_location_live_until, state.liveUntil),
                subtitle = stringResource(R.string.groups_location_live_hint),
                icon = AetherIcon.Stop.image,
                danger = true,
                onClick = actions::onStopLive,
                modifier = Modifier.testTag(LocationTags.STOP_LIVE),
            )
            return@Column
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LiveDuration.entries.forEach { duration ->
                AetherChip(
                    label = stringResource(duration.label()),
                    selected = state.duration == duration,
                    role = Role.RadioButton,
                    onClick = { actions.onDuration(duration) },
                    modifier = Modifier.testTag(LocationTags.duration(duration)),
                )
            }
        }
        GroupsRow(
            title = stringResource(R.string.groups_location_start_live),
            subtitle = stringResource(R.string.groups_location_live_hint),
            icon = AetherIcon.Location.image,
            enabled = state.position != null && !state.working,
            onClick = actions::onStartLive,
            modifier = Modifier.testTag(LocationTags.START_LIVE),
        )
    }
}

/**
 * The place under a big bubble: the graticule bulges as it would through a lens, the ring is the accuracy to scale and
 * the pearl in the middle is you. No map tiles are fetched, so nobody but the chat learns the position.
 */
@Composable
private fun MapGlobe(position: PositionUi?) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    val description = stringResource(R.string.groups_location_map)
    Box(
        Modifier
            .size(GLOBE)
            .squish(press, give = Give.Soft)
            .soapBubble(filled = true, flowing = true, seed = 2.6f, press = press)
            .semantics { contentDescription = description }
            .testTag(LocationTags.MAP),
        contentAlignment = Alignment.Center,
    ) {
        if (position == null) {
            BubbleLoader()
            return@Box
        }
        Canvas(Modifier.fillMaxSize().clip(CircleShape)) {
            drawGraticule(position, colors.ink.copy(alpha = 0.22f))
            position.accuracyMeters?.takeIf { it > 0f }?.let { meters ->
                val pixels = meters / MapProjection.metersPerPixel(position.latitude, ZOOM)
                val radius = pixels.toFloat().coerceIn(MIN_RING, size.maxDimension)
                drawCircle(colors.ink.copy(alpha = 0.10f), radius, center)
            }
        }
        Box(Modifier.size(PEARL).matter(AetherTheme.matter.mine, MatterShape.Bead), contentAlignment = Alignment.Center) {
            Icon(AetherIcon.Location.image, contentDescription = null, tint = colors.onOutgoingBubble, modifier = Modifier.size(24.dp))
        }
    }
}

/** Meridians and parallels around [position], bent outwards by the glass. */
private fun DrawScope.drawGraticule(position: PositionUi, color: Color) {
    val step = MapProjection.gridStepDegrees(ZOOM, size.width.toInt())
    val cx = MapProjection.worldX(position.longitude, ZOOM)
    val cy = MapProjection.worldY(position.latitude, ZOOM)
    val stroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round)
    for (i in -GRID_SPAN..GRID_SPAN) {
        val lon = (floor(position.longitude / step) + i) * step
        val lat = (floor(position.latitude / step) + i) * step
        val x = (MapProjection.worldX(lon, ZOOM) - cx).toFloat()
        val y = (MapProjection.worldY(lat, ZOOM) - cy).toFloat()
        drawPath(lensed { t -> Offset(x, t * size.height) }, color, style = stroke)
        drawPath(lensed { t -> Offset(t * size.width, y) }, color, style = stroke)
    }
}

/** A straight line as it looks through the bubble; [at] gives its points from the middle, for -0.5..0.5. */
private inline fun DrawScope.lensed(at: (Float) -> Offset): Path {
    val radius = size.minDimension / 2f
    val path = Path()
    for (i in 0..LENS_STEPS) {
        val bent = MapLens.bend(at(i.toFloat() / LENS_STEPS - 0.5f) * REACH / radius) * radius + center
        if (i == 0) path.moveTo(bent.x, bent.y) else path.lineTo(bent.x, bent.y)
    }
    return path
}

/** How a bubble magnifies what lies under it, unit-tested. */
internal object MapLens {
    /** Where the point [p] (in units of the bubble's radius) appears: pushed outwards near the middle, never over the rim. */
    fun bend(p: Offset): Offset {
        val far = p.getDistance()
        if (far == 0f) return p
        return p * (tanh(far * STRENGTH) / far)
    }

    private const val STRENGTH = 1.15f
}

@Composable
private fun coordinates(position: PositionUi): String {
    val base = String.format(Locale.getDefault(), "\u2066%.5f, %.5f\u2069", position.latitude, position.longitude)
    return position.accuracyMeters?.let { "$base · " + stringResource(R.string.groups_location_accuracy, it.toInt()) } ?: base
}

private fun LiveDuration.label(): Int = when (this) {
    LiveDuration.MINUTES_15 -> R.string.groups_location_15m
    LiveDuration.HOUR_1 -> R.string.groups_location_1h
    LiveDuration.HOURS_8 -> R.string.groups_location_8h
}

object LocationTags {
    const val ALLOW = "location-allow"
    const val REFRESH = "location-refresh"
    const val MAP = "location-map"
    const val COORDINATES = "location-coordinates"
    const val LABEL = "location-label"
    const val SEND_PIN = "location-send-pin"
    const val START_LIVE = "location-start-live"
    const val STOP_LIVE = "location-stop-live"

    fun duration(duration: LiveDuration) = "location-duration-${duration.name}"
}

private val GLOBE = 280.dp
private val PEARL = 46.dp
private const val LENS_STEPS = 32
private const val REACH = 1.7f
private const val ZOOM = 16
private const val GRID_SPAN = 5
private const val MIN_RING = 6f
