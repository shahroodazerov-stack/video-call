package com.aether.feature.settings.storage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.drawMatter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsMargin
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlinx.collections.immutable.ImmutableList

/** Where a bubble of the storage raft lies, in units of the raft's radius around its middle; unit-tested. */
@Immutable
internal data class PackedBubble(val x: Float, val y: Float, val radius: Float)

/** Packs bubbles whose areas are the shares, the largest in the middle and every other one leaning on two before it. */
internal object BubblePacking {
    private const val GAP = 0.03f

    fun pack(shares: List<Float>): List<PackedBubble> {
        if (shares.isEmpty()) return emptyList()
        val radii = shares.map { sqrt(it.coerceAtLeast(SMALLEST_SHARE)) }
        val placed = ArrayList<PackedBubble>(radii.size)
        radii.forEach { radius -> placed += spotFor(radius, placed) }
        val middle = middleOf(placed)
        val reach = placed.maxOf { it.reachFrom(middle.x, middle.y) }
        return placed.map { PackedBubble((it.x - middle.x) / reach, (it.y - middle.y) / reach, it.radius / reach) }
    }

    private fun PackedBubble.reachFrom(fromX: Float, fromY: Float): Float = hypot(x - fromX, y - fromY) + radius

    /** The middle of the smallest circle around all bubbles, so that the raft sits centred: steps towards the farthest one. */
    private fun middleOf(placed: List<PackedBubble>): Offset {
        var x = 0f
        var y = 0f
        for (step in 1..CENTRING_STEPS) {
            val far = placed.maxBy { it.reachFrom(x, y) }
            x += (far.x - x) / (step + 1)
            y += (far.y - y) / (step + 1)
        }
        return Offset(x, y)
    }

    private fun spotFor(radius: Float, placed: List<PackedBubble>): PackedBubble {
        if (placed.isEmpty()) return PackedBubble(0f, 0f, radius)
        if (placed.size == 1) return PackedBubble(placed[0].radius + radius + GAP, 0f, radius)
        var best: PackedBubble? = null
        for (i in placed.indices) {
            for (j in i + 1 until placed.size) {
                for (candidate in touching(placed[i], placed[j], radius)) {
                    val free = placed.none { hypot(it.x - candidate.x, it.y - candidate.y) < it.radius + radius + GAP * SLACK }
                    val current = best
                    if (free && (current == null || hypot(candidate.x, candidate.y) < hypot(current.x, current.y))) best = candidate
                }
            }
        }
        return best ?: PackedBubble(placed.maxOf { it.x + it.radius } + radius + GAP, 0f, radius)
    }

    /** The two places where a bubble of [radius] touches both [a] and [b]. */
    private fun touching(a: PackedBubble, b: PackedBubble, radius: Float): List<PackedBubble> {
        val fromA = a.radius + radius + GAP
        val fromB = b.radius + radius + GAP
        val dx = b.x - a.x
        val dy = b.y - a.y
        val apart = hypot(dx, dy)
        if (apart == 0f || apart > fromA + fromB) return emptyList()
        val along = (fromA * fromA - fromB * fromB + apart * apart) / (2f * apart)
        val aside = sqrt((fromA * fromA - along * along).coerceAtLeast(0f))
        val px = a.x + along * dx / apart
        val py = a.y + along * dy / apart
        return listOf(
            PackedBubble(px - aside * dy / apart, py + aside * dx / apart, radius),
            PackedBubble(px + aside * dy / apart, py - aside * dx / apart, radius),
        )
    }

    private const val SMALLEST_SHARE = 0.004f
    private const val SLACK = 0.98f
    private const val CENTRING_STEPS = 400
}

/**
 * Storage as a raft: one bubble per chat, its area the share it takes. Large ones carry their name and size; the list
 * below has them all in words. Pressing one offers to clear that chat.
 */
@Composable
internal fun StorageRaft(
    slices: ImmutableList<StorageSlice>,
    names: (StorageSlice) -> String,
    description: String,
    onPick: (chatId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spots = remember(slices) { BubblePacking.pack(slices.map { it.fraction }) }
    BoxWithConstraints(
        modifier.fillMaxWidth().semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val side = minOf(maxWidth, RAFT)
        Box(Modifier.size(side)) {
            slices.forEachIndexed { index, slice ->
                key(slice.chatId ?: OTHERS) {
                    val spot = spots[index]
                    val diameter = side * spot.radius
                    SliceBubble(
                        slice = slice,
                        name = names(slice),
                        diameter = diameter,
                        seed = index * 2.1f,
                        onPick = onPick,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(x = side / 2 * spot.x, y = side / 2 * spot.y)
                            .size(diameter),
                    )
                }
            }
        }
    }
}

@Composable
private fun SliceBubble(
    slice: StorageSlice,
    name: String,
    diameter: Dp,
    seed: Float,
    onPick: (String) -> Unit,
    modifier: Modifier,
) {
    val press = rememberPress()
    val chatId = slice.chatId
    val size = formatBytes(slice.bytes)
    Box(
        modifier
            .riseIn()
            .squish(press, enabled = chatId != null, give = Give.Soft)
            .soapBubble(flowing = true, seed = seed, press = press)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = chatId != null,
                role = Role.Button,
            ) { chatId?.let(onPick) }
            .clearAndSetSemantics { contentDescription = "$name، $size" },
        contentAlignment = Alignment.Center,
    ) {
        if (diameter < LABELLED) return@Box
        Column(Modifier.padding(horizontal = diameter * 0.14f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                name,
                style = AetherTheme.typography.label,
                color = AetherTheme.colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Text(size, style = AetherTheme.typography.labelSmall, color = AetherTheme.colors.inkSecondary, maxLines = 1)
        }
    }
}

/**
 * What one codec saved: the groove is as long as the data was, and the filled part is what really had to be sent.
 * Grooves are scaled against [maxRaw] so codecs are comparable; mirrored in RTL.
 */
@Composable
internal fun SavingsBar(savings: SavingsUi, maxRaw: Long, title: String, detail: String) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val light = rememberStudioLight()
    val description = stringResource(R.string.settings_a11y_pair, title, detail)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsMargin, vertical = 8.dp)
            .clearAndSetSemantics { contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, modifier = Modifier.weight(1f))
            Text(detail, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
        }
        Spacer(
            Modifier.fillMaxWidth().height(18.dp).drawBehind {
                if (maxRaw <= 0) return@drawBehind
                val rtl = layoutDirection == LayoutDirection.Rtl
                val raw = (size.width * savings.rawBytes / maxRaw).coerceAtLeast(size.height)
                drawMatter(matter.well, MatterShape.Capsule, light, Offset(if (rtl) size.width - raw else 0f, 0f), Size(raw, size.height))
                if (savings.wireBytes <= 0) return@drawBehind
                val rim = 3.dp.toPx()
                val high = size.height - 2 * rim
                val sent = ((raw - 2 * rim) * savings.wireBytes / savings.rawBytes.coerceAtLeast(1)).coerceIn(high, raw - 2 * rim)
                val at = Offset(if (rtl) size.width - rim - sent else rim, rim)
                drawMatter(matter.mine, MatterShape.Capsule, light, at, Size(sent, high))
            },
        )
    }
}

private const val OTHERS = "others"
private val RAFT = 330.dp
private val LABELLED = 84.dp
