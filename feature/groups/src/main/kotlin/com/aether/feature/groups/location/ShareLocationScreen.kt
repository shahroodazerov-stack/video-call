package com.aether.feature.groups.location

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.ShareLocation
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.location.AndroidLocationSource
import com.aether.core.sync.location.LiveDuration
import com.aether.core.sync.location.MapProjection
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsHeaderOrbAction
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import java.util.Locale
import kotlin.math.floor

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
    AetherScaffold(
        topBar = {
            GroupsTopBar(title = stringResource(R.string.groups_location_title), subtitle = null, onBack = onBack) {
                if (state.permissionGranted) {
                    GroupsHeaderOrbAction(
                        icon = Icons.Rounded.MyLocation,
                        contentDescription = stringResource(R.string.groups_location_refresh),
                        onClick = actions::onRefresh,
                        modifier = Modifier.testTag(LocationTags.REFRESH),
                    )
                }
            }
        },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.permissionGranted) {
                PermissionCard(onRequestPermission)
                return@Column
            }
            MapPreview(state.position, Modifier.fillMaxWidth().aspectRatio(MAP_ASPECT))
            Text(
                state.position?.let { coordinates(it) } ?: stringResource(R.string.groups_location_locating),
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.testTag(LocationTags.COORDINATES),
            )
            GroupsTextField(
                state.label,
                actions::onLabel,
                stringResource(R.string.groups_location_label),
                fieldTag = LocationTags.LABEL,
            )
            PrimaryPillButton(
                text = stringResource(R.string.groups_location_send_pin),
                onClick = actions::onSendPin,
                enabled = state.position != null,
                busy = state.working,
                modifier = Modifier.fillMaxWidth().testTag(LocationTags.SEND_PIN),
            )
            SectionHeader(stringResource(R.string.groups_location_live))
            LiveCard(state, actions)
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun PermissionCard(onRequestPermission: () -> Unit) {
    GroupsCard(horizontalMargin = 0.dp) {
        GroupsRow(
            title = stringResource(R.string.groups_location_allow),
            subtitle = stringResource(R.string.groups_location_allow_hint),
            icon = Icons.Rounded.Place,
            onClick = onRequestPermission,
            modifier = Modifier.testTag(LocationTags.ALLOW),
        )
    }
}

@Composable
private fun LiveCard(state: ShareLocationUiState, actions: ShareLocationActions) {
    GroupsCard(horizontalMargin = 0.dp) {
        if (state.liveUntil != null) {
            GroupsRow(
                title = stringResource(R.string.groups_location_live_until, state.liveUntil),
                subtitle = stringResource(R.string.groups_location_live_hint),
                icon = Icons.Rounded.StopCircle,
                destructive = true,
                onClick = actions::onStopLive,
                modifier = Modifier.testTag(LocationTags.STOP_LIVE),
            )
            return@GroupsCard
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LiveDuration.entries.forEach { duration ->
                FilterChip(
                    selected = state.duration == duration,
                    onClick = { actions.onDuration(duration) },
                    label = { Text(stringResource(duration.label())) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AetherTheme.colors.accent.copy(alpha = 0.18f),
                        selectedLabelColor = AetherTheme.colors.ink,
                        labelColor = AetherTheme.colors.inkSecondary,
                    ),
                    modifier = Modifier.testTag(LocationTags.duration(duration)),
                )
            }
        }
        GroupsRow(
            title = stringResource(R.string.groups_location_start_live),
            subtitle = stringResource(R.string.groups_location_live_hint),
            icon = Icons.Rounded.ShareLocation,
            onClick = if (state.position != null && !state.working) actions::onStartLive else null,
            modifier = Modifier.testTag(LocationTags.START_LIVE),
        )
    }
}

/**
 * The same schematic map the message thumbnail shows (graticule, accuracy ring to scale, pin), drawn live so the user
 * sees exactly what will be shared. No map tiles are fetched: nobody but the chat learns the position.
 */
@Composable
private fun MapPreview(position: PositionUi?, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val land = colors.surface
    val grid = colors.hairline
    val accent = colors.accent
    val description = stringResource(R.string.groups_location_map)
    AetherCeramicCard(
        modifier = modifier.semantics { contentDescription = description }.testTag(LocationTags.MAP),
        shape = RoundedCornerShape(24.dp),
        elevated = false,
    ) {
        Canvas(Modifier.fillMaxSize().background(land)) {
            val pos = position ?: return@Canvas
            val zoom = ZOOM
            val step = MapProjection.gridStepDegrees(zoom, size.width.toInt())
            val cx = MapProjection.worldX(pos.longitude, zoom)
            val cy = MapProjection.worldY(pos.latitude, zoom)
            val span = step * GRID_SPAN
            var lon = floor((pos.longitude - span) / step) * step
            while (lon <= pos.longitude + span) {
                val x = (MapProjection.worldX(lon, zoom) - cx).toFloat() + size.width / 2
                drawLine(grid, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
                lon += step
            }
            var lat = floor((pos.latitude - span) / step) * step
            while (lat <= pos.latitude + span) {
                val y = (MapProjection.worldY(lat, zoom) - cy).toFloat() + size.height / 2
                drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 2f)
                lat += step
            }
            val center = Offset(size.width / 2, size.height / 2)
            pos.accuracyMeters?.takeIf { it > 0f }?.let { meters ->
                val radius = (meters / MapProjection.metersPerPixel(pos.latitude, zoom)).toFloat().coerceIn(MIN_RING, size.maxDimension)
                drawCircle(accent.copy(alpha = 0.16f), radius, center)
                drawCircle(accent.copy(alpha = 0.6f), radius, center, style = Stroke(width = 2f))
            }
            val pin = PIN_RADIUS.dp.toPx()
            val head = Offset(center.x, center.y - pin * 2)
            drawPath(
                Path().apply {
                    moveTo(center.x, center.y)
                    lineTo(center.x - pin * 0.8f, center.y - pin * 1.6f)
                    lineTo(center.x + pin * 0.8f, center.y - pin * 1.6f)
                    close()
                },
                accent,
            )
            drawCircle(accent, pin, head)
            drawCircle(Color.White, pin / 2.5f, head)
        }
    }
}

private fun coordinates(position: PositionUi): String {
    val base = String.format(Locale.ROOT, "%.5f, %.5f", position.latitude, position.longitude)
    return position.accuracyMeters?.let { "$base · ±${it.toInt()} m" } ?: base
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

private const val MAP_ASPECT = 16f / 9f
private const val ZOOM = 16
private const val GRID_SPAN = 3
private const val PIN_RADIUS = 10
private const val MIN_RING = 6f
