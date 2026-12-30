package com.aether.core.designsystem.audio

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList

private val BarWidth = 3.dp
private val BarGap = 2.dp
private val TrackHeight = 32.dp
private const val SCRUB_DETENT_BUCKETS = 20

private val SpeedPillTactileSpec = TactilePressSpec(
    pressedScale = 0.94f,
    maxTiltDegrees = 3.0f,
    rippleMaxRadiusDp = 56f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

/**
 * Smoked-glass voice-note player: brushed champagne-gold 3D play orb, a Canvas crystal waveform whose played
 * bars glow from Nishapur turquoise to brushed gold over subtle frosted basalt ticks, mechanical haptic detents
 * while scrubbing, a tabular duration label and a 1×/1.5×/2× speed pill.
 */
@Composable
fun AetherAudioScrubber(
    samples: ImmutableList<Float>,
    progress: Float,
    isPlaying: Boolean,
    speed: PlaybackSpeed,
    durationLabel: String,
    onPlayPause: () -> Unit,
    onSeek: (Float) -> Unit,
    onSpeedChange: (PlaybackSpeed) -> Unit,
    modifier: Modifier = Modifier,
    isOutgoing: Boolean = false,
) {
    val colors = AetherTheme.colors
    val ink = if (isOutgoing) colors.onOutgoingBubble else colors.onIncomingBubble
    val secondary = if (isOutgoing) colors.onOutgoingBubbleSecondary else colors.onIncomingBubbleSecondary
    val playedStart = when {
        !isOutgoing -> colors.causticGlow
        colors.isDark -> lerp(colors.onOutgoingBubble, colors.causticGlow, OUTGOING_CRYSTAL_BLEND)
        else -> colors.onOutgoingBubble
    }
    val playedEnd = if (isOutgoing && !colors.isDark) {
        lerp(colors.onOutgoingBubble, colors.specularHighlight, LIGHT_OUTGOING_GOLD_BLEND)
    } else {
        colors.specularHighlight
    }
    val unplayed = when {
        isOutgoing -> secondary.copy(alpha = OUTGOING_UNPLAYED_ALPHA)
        colors.isDark -> colors.inkSecondary.copy(alpha = BASALT_TICK_ALPHA)
        else -> colors.inkSecondary.copy(alpha = LIGHT_TICK_ALPHA)
    }
    Row(
        modifier = modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val playLabel = stringResource(if (isPlaying) R.string.aether_audio_pause else R.string.aether_audio_play)
        AetherOrbButton(
            onClick = onPlayPause,
            contentDescription = playLabel,
            size = 40.dp,
            style = OrbStyle.BrushedGold,
            active = isPlaying,
            haptic = HapticEvent.CeramicTap,
        ) {
            Icon(
                imageVector = AetherIcons.vector(if (isPlaying) AetherIcon.Pause else AetherIcon.Play, AetherIconSize.Compact),
                contentDescription = null,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            WaveformTrack(
                samples = samples,
                progress = progress,
                playedStartColor = playedStart,
                playedEndColor = playedEnd,
                unplayedColor = unplayed,
                glowColor = colors.causticGlow,
                onSeek = onSeek,
            )
            Text(durationLabel, style = AetherTheme.typography.timestamp, color = secondary)
        }
        PlaybackSpeedPill(speed = speed, color = ink, onClick = { onSpeedChange(speed.next()) })
    }
}

private const val OUTGOING_CRYSTAL_BLEND = 0.32f
private const val LIGHT_OUTGOING_GOLD_BLEND = 0.35f
private const val OUTGOING_UNPLAYED_ALPHA = 0.34f
private const val BASALT_TICK_ALPHA = 0.30f
private const val LIGHT_TICK_ALPHA = 0.34f

@Composable
private fun WaveformTrack(
    samples: ImmutableList<Float>,
    progress: Float,
    playedStartColor: Color,
    playedEndColor: Color,
    unplayedColor: Color,
    glowColor: Color,
    onSeek: (Float) -> Unit,
) {
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects
    val eco = AetherTheme.ecoMode
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var scrub by remember { mutableStateOf<Float?>(null) }
    var lastDetentBucket by remember { mutableIntStateOf(-1) }
    val animated = animateFloatAsState(progress.coerceIn(0f, 1f), motion.swipeSnap(), label = "waveProgress")
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentHaptics by rememberUpdatedState(haptics)
    val currentSound by rememberUpdatedState(soundEffects)
    val description = stringResource(R.string.aether_audio_scrubber)

    fun triggerDetentIfCrossed(fraction: Float, force: Boolean) {
        val bucket = (fraction.coerceIn(0f, 1f) * SCRUB_DETENT_BUCKETS).toInt()
        if (force || bucket != lastDetentBucket) {
            lastDetentBucket = bucket
            currentHaptics.onMechanicalDetent()
            currentSound.play(TactileSound.DetentTick)
        }
    }

    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(TrackHeight)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(progress.coerceIn(0f, 1f), 0f..1f)
                setProgress { target ->
                    val clamped = target.coerceIn(0f, 1f)
                    currentHaptics.onMechanicalDetent()
                    currentOnSeek(clamped)
                    true
                }
            }
            .pointerInput(rtl) {
                detectTapGestures { offset ->
                    val fraction = WaveformMath.fractionAt(offset.x, size.width.toFloat(), rtl)
                    triggerDetentIfCrossed(fraction, force = true)
                    currentOnSeek(fraction)
                }
            }
            .pointerInput(rtl) {
                detectHorizontalDragGestures(
                    onDragStart = { start ->
                        val fraction = WaveformMath.fractionAt(start.x, size.width.toFloat(), rtl)
                        scrub = fraction
                        triggerDetentIfCrossed(fraction, force = true)
                    },
                    onDragEnd = {
                        scrub?.let(currentOnSeek)
                        scrub = null
                        lastDetentBucket = -1
                    },
                    onDragCancel = {
                        scrub = null
                        lastDetentBucket = -1
                    },
                ) { change, _ ->
                    change.consume()
                    val fraction = WaveformMath.fractionAt(change.position.x, size.width.toFloat(), rtl)
                    scrub = fraction
                    triggerDetentIfCrossed(fraction, force = false)
                }
            }
            .drawWithCache {
                // Bars are resampled once per size/sample set; progress frames only re-run the draw block.
                val barWidth = BarWidth.toPx()
                val gap = BarGap.toPx()
                val bars = WaveformMath.resample(samples, WaveformMath.barCount(size.width, barWidth, gap))
                onDrawBehind {
                    val shown = scrub ?: animated.value
                    drawCrystalBars(
                        bars = bars,
                        barWidth = barWidth,
                        gap = gap,
                        rtl = rtl,
                        progress = shown,
                        playedStart = playedStartColor,
                        playedEnd = playedEndColor,
                        unplayed = unplayedColor,
                        glowColor = glowColor,
                        eco = eco,
                    )
                }
            },
    )
}

private fun DrawScope.drawCrystalBars(
    bars: FloatArray,
    barWidth: Float,
    gap: Float,
    rtl: Boolean,
    progress: Float,
    playedStart: Color,
    playedEnd: Color,
    unplayed: Color,
    glowColor: Color,
    eco: Boolean,
) {
    if (bars.isEmpty()) return
    val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
    val playheadIndex = ((progress * bars.size).toInt() - 1).coerceIn(0, bars.lastIndex)
    val lastIdx = bars.lastIndex.coerceAtLeast(1).toFloat()
    bars.forEachIndexed { index, amplitude ->
        val height = (size.height * amplitude).coerceAtLeast(barWidth)
        val slot = if (rtl) bars.size - 1 - index else index
        val left = slot * (barWidth + gap)
        val top = (size.height - height) / 2f
        val played = (index + 0.5f) / bars.size <= progress
        if (played) {
            val t = (index / lastIdx).coerceIn(0f, 1f)
            val barColor = lerp(playedStart, playedEnd, t)
            if (!eco && index == playheadIndex && progress > 0.01f) {
                val glowRadius = (height * 0.72f).coerceAtLeast(barWidth * 2.4f)
                val center = Offset(left + barWidth / 2f, size.height / 2f)
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to glowColor.copy(alpha = PLAYHEAD_GLOW_ALPHA),
                        1.0f to Color.Transparent,
                        center = center,
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = center,
                )
            }
            drawRoundRect(
                brush = Brush.verticalGradient(
                    0.0f to lerp(barColor, Color.White, 0.24f),
                    0.5f to barColor,
                    1.0f to barColor.copy(alpha = 0.88f),
                    startY = top,
                    endY = top + height,
                ),
                topLeft = Offset(left, top),
                size = Size(barWidth, height),
                cornerRadius = radius,
            )
        } else {
            drawRoundRect(
                color = unplayed,
                topLeft = Offset(left, top),
                size = Size(barWidth, height),
                cornerRadius = radius,
            )
        }
    }
}

private inline fun DrawScope.drawBars(bars: FloatArray, barWidth: Float, gap: Float, rtl: Boolean, color: (Int) -> Color) {
    val radius = CornerRadius(barWidth / 2, barWidth / 2)
    bars.forEachIndexed { index, amplitude ->
        val height = (size.height * amplitude).coerceAtLeast(barWidth)
        val slot = if (rtl) bars.size - 1 - index else index
        val left = slot * (barWidth + gap)
        drawRoundRect(
            color = color(index),
            topLeft = Offset(left, (size.height - height) / 2),
            size = Size(barWidth, height),
            cornerRadius = radius,
        )
    }
}

/** 1× / 1.5× / 2× smoked-glass crystal toggle in the monospace telemetry face. */
@Composable
fun PlaybackSpeedPill(speed: PlaybackSpeed, color: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val description = stringResource(R.string.aether_audio_speed, speed.label)
    Box(
        modifier = modifier
            .widthIn(min = 44.dp)
            .aetherTactilePress(
                enabled = true,
                spec = SpeedPillTactileSpec,
                causticColor = colors.specularHighlight,
            )
            .clip(CircleShape)
            .background(color.copy(alpha = SPEED_PILL_ALPHA), CircleShape)
            .border(0.75.dp, colors.specularHighlight.copy(alpha = SPEED_PILL_RIM_ALPHA), CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = speed,
            transitionSpec = { (scaleIn(motion.bubblePop()) + fadeIn(motion.fade())) togetherWith fadeOut(motion.fade()) },
            label = "speed",
        ) { value ->
            // Rates such as "1.5×" are numeric notation and must not be bidi-mirrored in RTL locales.
            Text(value.label, style = AetherTheme.typography.telemetry.copy(textDirection = TextDirection.Ltr), color = color)
        }
    }
}

private const val SPEED_PILL_ALPHA = 0.14f
private const val SPEED_PILL_RIM_ALPHA = 0.30f
private const val PLAYHEAD_GLOW_ALPHA = 0.34f

/**
 * Live microphone meter for recording: the most recent amplitudes scroll in from the end edge, the newest bar in
 * the live crystal color.
 */
@Composable
fun AetherVoiceRecorderWaveform(
    amplitudes: ImmutableList<Float>,
    modifier: Modifier = Modifier,
    color: Color = AetherTheme.colors.ink,
    liveColor: Color = AetherTheme.colors.error,
) {
    val colors = AetherTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val description = stringResource(R.string.aether_audio_recording)
    val historyStart = lerp(color, colors.causticGlow, 0.38f).copy(alpha = LIVE_HISTORY_ALPHA)
    val historyEnd = lerp(color, colors.specularHighlight, 0.25f).copy(alpha = LIVE_HISTORY_ALPHA)
    Spacer(
        modifier
            .fillMaxWidth()
            .height(TrackHeight)
            .semantics { contentDescription = description }
            .drawWithCache {
                val barWidth = BarWidth.toPx()
                val gap = BarGap.toPx()
                val bars = WaveformMath.liveWindow(amplitudes, WaveformMath.barCount(size.width, barWidth, gap))
                val denom = bars.lastIndex.coerceAtLeast(1).toFloat()
                onDrawBehind {
                    drawBars(bars, barWidth, gap, rtl) { index ->
                        if (index == bars.lastIndex) liveColor else lerp(historyStart, historyEnd, index / denom)
                    }
                }
            },
    )
}

private const val LIVE_HISTORY_ALPHA = 0.78f
