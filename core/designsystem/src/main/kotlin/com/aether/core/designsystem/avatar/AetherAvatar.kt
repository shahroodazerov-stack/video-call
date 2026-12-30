package com.aether.core.designsystem.avatar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.matter.BubbleMotion
import com.aether.core.designsystem.matter.Dent
import com.aether.core.designsystem.matter.FragileBubble
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList

/** Story state around an avatar. */
enum class StoryRingState { None, Unseen, Seen, CloseFriends }

@Immutable
data class AvatarUiModel(
    /** Stable identity that picks the pigment and the film pattern (never the editable display name). */
    val id: String,
    val displayName: String,
    val imageUrl: String? = null,
    val isOnline: Boolean = false,
    val story: StoryRingState = StoryRingState.None,
)

/**
 * A person: their picture, or their initial on a pigment, held inside a soap bubble. An unseen story puts a second,
 * flowing bubble around the first one; a seen story leaves a thin line where it was.
 *
 * @param press give it the state of the surrounding touch target and the film dents under the finger
 */
@Composable
fun AetherAvatar(
    model: AvatarUiModel,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    contentDescription: String? = model.displayName,
    press: Dent = Dent.None,
    motion: BubbleMotion = BubbleMotion.Still,
) {
    val inset = if (model.story == StoryRingState.None) 0.dp else (size * RING_FRACTION).coerceIn(4.dp, 12.dp)
    Box(
        modifier = modifier
            .size(size)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        StoryRing(model.story, model.id)
        AvatarImage(model, Modifier.fillMaxSize().padding(inset), press, motion)
        if (model.isOnline) PresenceBead(size)
    }
}

/** The bubble alone, without story or presence. */
@Composable
fun AvatarImage(
    model: AvatarUiModel,
    modifier: Modifier = Modifier,
    press: Dent = Dent.None,
    motion: BubbleMotion = BubbleMotion.Still,
) {
    val pigment = remember(model.id) { Monogram.pigmentFor(model.id) }
    Box(
        modifier = modifier
            .soapBubble(filled = true, seed = pigment.seed, press = press, motion = motion)
            .clip(CircleShape)
            .drawBehind {
                drawCircle(
                    Brush.radialGradient(
                        listOf(pigment.lit, pigment.ground),
                        center = Offset(size.width * 0.62f, size.height * 0.78f),
                        radius = size.minDimension * 0.66f,
                    ),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (model.imageUrl == null) {
            MonogramLetter(model.displayName)
        } else {
            AsyncImage(
                model = ImageRequest.Builder(LocalPlatformContext.current).data(model.imageUrl).crossfade(true).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * A person as large as the screen allows: their initial afloat in the film itself, or their picture in the middle of
 * it. It can be played with like every big bubble.
 */
@Composable
fun PersonBubble(
    model: AvatarUiModel,
    size: Dp,
    modifier: Modifier = Modifier,
    motion: BubbleMotion? = null,
    bubble: FragileBubble = rememberFragileBubble(),
) {
    val seed = remember(model.id) { Monogram.pigmentFor(model.id).seed }
    PlayBubble(size = size, modifier = modifier, seed = seed, motion = motion, bubble = bubble) {
        if (model.imageUrl == null) {
            Box(Modifier.fillMaxSize()) { MonogramLetter(model.displayName, AetherTheme.colors.ink) }
        } else {
            AetherAvatar(model, size = size * PICTURE_FRACTION, contentDescription = null, motion = motion ?: BubbleMotion.Still)
        }
    }
}

/** Sized from the bubble rather than the font scale, so the letter always sits in the middle. */
@Composable
private fun BoxScope.MonogramLetter(name: String, color: Color = Monogram.Ink) {
    val letter = remember(name) { Monogram.letter(name) }
    BoxWithConstraints(Modifier.matchParentSize().clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        val fontSize = with(LocalDensity.current) { (minOf(maxWidth, maxHeight) * LETTER_FRACTION).toSp() }
        Text(
            text = letter,
            style = AetherTheme.typography.sculpted.copy(fontSize = fontSize, lineHeight = fontSize * 1.2f),
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
private fun BoxScope.StoryRing(state: StoryRingState, id: String) {
    val colors = AetherTheme.colors
    val ring = when (state) {
        StoryRingState.None -> return
        StoryRingState.Unseen -> {
            val seed = remember(id) { Monogram.pigmentFor(id).seed + 2f }
            Modifier.soapBubble(flowing = true, seed = seed)
        }
        StoryRingState.CloseFriends -> Modifier.border(2.5.dp, colors.closeFriends, CircleShape)
        StoryRingState.Seen -> Modifier.border(1.5.dp, colors.inkTertiary.copy(alpha = 0.55f), CircleShape)
    }
    Spacer(Modifier.matchParentSize().then(ring))
}

/** A green gel bead in a gap cut out of the bubble. */
@Composable
private fun BoxScope.PresenceBead(avatar: Dp) {
    val colors = AetherTheme.colors
    val bead = (avatar * PRESENCE_FRACTION).coerceIn(9.dp, 26.dp)
    Box(
        Modifier
            .align(Alignment.BottomEnd)
            .offset(x = bead * 0.08f, y = bead * 0.08f)
            .size(bead)
            .background(colors.canvas, CircleShape)
            .padding(bead * 0.16f)
            .matter(remember(colors.online) { Matter(colors.online, gel = true) }, MatterShape.Bead),
    )
}

private const val RING_FRACTION = 0.12f
private const val PRESENCE_FRACTION = 0.25f
private const val LETTER_FRACTION = 0.56f
private const val PICTURE_FRACTION = 0.62f

/** One bubble of a cluster: centre and diameter in units of the whole. */
@Immutable
data class ClusterBubble(val x: Float, val y: Float, val diameter: Float)

/** How the bubbles of a group stick together. */
object GroupCluster {
    const val MAX_BUBBLES = 4

    fun bubbles(count: Int): List<ClusterBubble> = when (count.coerceIn(0, MAX_BUBBLES)) {
        0 -> emptyList()
        1 -> listOf(ClusterBubble(0.5f, 0.5f, 1f))
        2 -> listOf(ClusterBubble(0.32f, 0.34f, 0.60f), ClusterBubble(0.71f, 0.71f, 0.50f))
        3 -> listOf(ClusterBubble(0.35f, 0.29f, 0.54f), ClusterBubble(0.77f, 0.54f, 0.42f), ClusterBubble(0.37f, 0.77f, 0.42f))
        else -> listOf(
            ClusterBubble(0.31f, 0.27f, 0.50f),
            ClusterBubble(0.75f, 0.35f, 0.38f),
            ClusterBubble(0.67f, 0.77f, 0.44f),
            ClusterBubble(0.24f, 0.71f, 0.38f),
        )
    }
}

/** A group without a picture: its first members as a clump of bubbles. */
@Composable
fun AetherGroupAvatar(
    members: ImmutableList<AvatarUiModel>,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    contentDescription: String? = null,
) {
    Box(
        modifier
            .size(size)
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription },
    ) {
        GroupCluster.bubbles(members.size).forEachIndexed { index, bubble ->
            AvatarImage(
                model = members[index],
                modifier = Modifier
                    .offset(x = size * (bubble.x - bubble.diameter / 2f), y = size * (bubble.y - bubble.diameter / 2f))
                    .size(size * bubble.diameter),
            )
        }
    }
}
