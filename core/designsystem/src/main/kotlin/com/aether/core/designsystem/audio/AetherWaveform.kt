package com.aether.core.designsystem.audio

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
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
import com.aether.core.designsystem.bubble.bubbleInk
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList

private val BarWidth = 3.dp
private val BarGap = 2.dp
private val TrackHeight = 32.dp
private const val SCRUB_DETENT_BUCKETS = 20

/**
 * Voice-note player. The bars are a surface like everything else: they swell under the finger that scrubs them, with
 * a haptic notch every twentieth of the note.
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
    val ink = bubbleInk(isOutgoing)
    Row(
        modifier = modifier.padding(horizontal = 9.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        AetherPebble(
            onClick = onPlayPause,
            contentDescription = stringResource(if (isPlaying) R.string.aether_audio_pause else R.string.aether_audio_play),
            size = 46.dp,
            style = if (isOutgoing) PebbleStyle.Quiet else PebbleStyle.Mine,
        ) {
            Icon(
                imageVector = AetherIcons.vector(if (isPlaying) AetherIcon.Pause else AetherIcon.Play, AetherIconSize.Compact),
                contentDescription = null,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            WaveformTrack(samples, progress, played = ink.primary, unplayed = ink.secondary.copy(alpha = UNPLAYED_ALPHA), onSeek = onSeek)
            Text(durationLabel, style = AetherTheme.typography.timestamp, color = ink.secondary)
        }
        PlaybackSpeedPill(speed = speed, color = ink.primary, onClick = { onSpeedChange(speed.next()) })
    }
}

private const val UNPLAYED_ALPHA = 0.42f

@Composable
private fun WaveformTrack(
    samples: ImmutableList<Float>,
    progress: Float,
    played: Color,
    unplayed: Color,
    onSeek: (Float) -> Unit,
) {
    val motion = AetherTheme.motion
    val haptics = AetherTheme.haptics
    val soundEffects = AetherTheme.soundEffects
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var scrub by remember { mutableStateOf<Float?>(null) }
    var lastDetentBucket by remember { mutableIntStateOf(-1) }
    val swell = animateFloatAsState(if (scrub != null) 1f else 0f, motion.orbBloom(), label = "waveSwell")
    var fingerX by remember { mutableFloatStateOf(0f) }
    val animated = animateFloatAsState(progress.coerceIn(0f, 1f), motion.swipeSnap(), label = "waveProgress")
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentHaptics by rememberUpdatedState(haptics)
    val currentSound by rememberUpdatedState(soundEffects)
    val description = stringResource(R.string.aether_audio_scrubber)

    fun triggerDetentIfCrossed(fraction: Float, force: Boolean) {
        val bucket = (fraction.coerceIn(0f, 1f) * SCRUB_DETENT_BUCKETS).toInt()
        if (force || bucket != lastDetentBucket) {
            lastDetentBucket = bucket
            currentHaptics.perform(HapticEvent.Detent)
            currentSound.play(TactileSound.Detent)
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
                    currentHaptics.perform(HapticEvent.Detent)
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
                        fingerX = start.x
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
                    fingerX = change.position.x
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
                    drawBars(bars, barWidth, gap, rtl, swell.value, fingerX) { index ->
                        if ((index + 0.5f) / bars.size <= shown) played else unplayed
                    }
                }
            },
    )
}

/** Bars around [fingerX] grow by up to [swell], and the ones beside them shrink a little, like a wave passing. */
private inline fun DrawScope.drawBars(
    bars: FloatArray,
    barWidth: Float,
    gap: Float,
    rtl: Boolean,
    swell: Float = 0f,
    fingerX: Float = 0f,
    color: (Int) -> Color,
) {
    val radius = CornerRadius(barWidth / 2, barWidth / 2)
    val reach = SWELL_REACH.toPx()
    bars.forEachIndexed { index, amplitude ->
        val slot = if (rtl) bars.size - 1 - index else index
        val left = slot * (barWidth + gap)
        val lift = if (swell == 0f) 0f else swell * WaveformMath.swellAt((left - fingerX) / reach)
        val height = (size.height * (amplitude + lift * SWELL_HEIGHT)).coerceIn(barWidth, size.height * MAX_SWELL)
        drawRoundRect(
            color = color(index),
            topLeft = Offset(left, (size.height - height) / 2),
            size = Size(barWidth, height),
            cornerRadius = radius,
        )
    }
}

private val SWELL_REACH = 26.dp
private const val SWELL_HEIGHT = 0.55f
private const val MAX_SWELL = 1.25f

/** 1× / 1.5× / 2× toggle. */
@Composable
fun PlaybackSpeedPill(speed: PlaybackSpeed, color: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val description = stringResource(R.string.aether_audio_speed, speed.label)
    Box(
        modifier = modifier
            .widthIn(min = 44.dp)
            .squish(give = Give.Soft, haptic = HapticEvent.Detent, sound = TactileSound.Detent)
            .clip(CircleShape)
            .background(color.copy(alpha = SPEED_PILL_ALPHA), CircleShape)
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

private const val SPEED_PILL_ALPHA = 0.10f

/** Live microphone meter: the latest amplitudes scroll in from the end edge, the newest bar in [liveColor]. */
@Composable
fun AetherVoiceRecorderWaveform(
    amplitudes: ImmutableList<Float>,
    modifier: Modifier = Modifier,
    color: Color = AetherTheme.colors.ink,
    liveColor: Color = AetherTheme.colors.error,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val description = stringResource(R.string.aether_audio_recording)
    Spacer(
        modifier
            .fillMaxWidth()
            .height(TrackHeight)
            .semantics { contentDescription = description }
            .drawWithCache {
                val barWidth = BarWidth.toPx()
                val gap = BarGap.toPx()
                val bars = WaveformMath.liveWindow(amplitudes, WaveformMath.barCount(size.width, barWidth, gap))
                onDrawBehind {
                    drawBars(bars, barWidth, gap, rtl) { index -> if (index == bars.lastIndex) liveColor else color }
                }
            },
    )
}
