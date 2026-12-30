package com.aether.core.designsystem.matter

import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.min
import kotlin.math.sin

/** Draws a lit pillow of [matter] behind the content. */
fun Modifier.matter(
    matter: Matter,
    shape: MatterShape,
    press: Dent = Dent.None,
    seed: Float = 0f,
): Modifier = composed {
    val light = rememberStudioLight()
    Modifier.then(PillowElement(matter, shape, light, press, seed))
}

private data class PillowElement(
    val matter: Matter,
    val shape: MatterShape,
    val light: StudioLight,
    val press: Dent,
    val seed: Float,
) : ModifierNodeElement<PillowNode>() {
    override fun create() = PillowNode(this)

    override fun update(node: PillowNode) {
        node.element = this
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "matter"
    }
}

private class PillowNode(var element: PillowElement) : Modifier.Node(), DrawModifierNode {
    private val outline = MatterShape.Pixels()

    override fun ContentDrawScope.draw() {
        val spec = element
        spec.shape.resolve(size, this, layoutDirection, outline)
        with(MatterRenderer) { pillow(spec.matter, outline, spec.light, spec.press, spec.seed) }
        drawContent()
    }
}

/**
 * What a bubble does besides reflecting. All values are read while drawing.
 */
@Stable
interface BubbleMotion {
    /** Loudness that shakes the film, 0..1. */
    val level: Float get() = 0f

    /** How far the film has torn open, 0..1, from the point ([popX], [popY]) in units of the radius. */
    val pop: Float get() = 0f
    val popX: Float get() = 0f
    val popY: Float get() = 0f

    /** No motion of its own. */
    object Still : BubbleMotion
}

/**
 * A soap bubble filling the smaller side of the element. An empty one is drawn behind the content; with [filled] it
 * is drawn over the content, which then looks seen through it.
 *
 * @param flowing the film drifts and the outline breathes while the light is alive
 * @param hero places the window reflection towards the middle, for bubbles large enough to show it
 */
fun Modifier.soapBubble(
    filled: Boolean = false,
    flowing: Boolean = false,
    hero: Boolean = !filled,
    seed: Float = 0f,
    press: Dent = Dent.None,
    motion: BubbleMotion = BubbleMotion.Still,
    thickness: Float? = null,
): Modifier = composed {
    val light = rememberStudioLight()
    val colors = AetherTheme.colors
    if (flowing) light.Flow()
    Modifier.then(
        BubbleElement(
            filled = filled,
            flowing = flowing && light.alive,
            lightZ = if (hero) BubbleLook.HERO_LIGHT else BubbleLook.FACE_LIGHT,
            seed = seed,
            thickness = thickness ?: colors.filmThickness,
            daylight = !colors.isDark,
            light = light,
            press = press,
            motion = motion,
        ),
    )
}

private data class BubbleElement(
    val filled: Boolean,
    val flowing: Boolean,
    val lightZ: Float,
    val seed: Float,
    val thickness: Float,
    val daylight: Boolean,
    val light: StudioLight,
    val press: Dent,
    val motion: BubbleMotion,
) : ModifierNodeElement<BubbleNode>() {
    override fun create() = BubbleNode(this)

    override fun update(node: BubbleNode) {
        node.element = this
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "soapBubble"
    }
}

private class BubbleNode(var element: BubbleElement) : Modifier.Node(), DrawModifierNode {
    private val look = BubbleLook()

    override fun ContentDrawScope.draw() {
        val spec = element
        look.thickness = spec.thickness
        look.seed = spec.seed
        look.lightZ = spec.lightZ
        look.filled = spec.filled
        look.daylight = spec.daylight
        look.time = if (spec.flowing) spec.light.time else 0f
        look.pop = spec.motion.pop
        look.popX = spec.motion.popX
        look.popY = spec.motion.popY
        breathe(look, spec)
        if (spec.filled) drawContent()
        val side = min(size.width, size.height)
        with(MatterRenderer) {
            bubble(look, spec.light, spec.press, Offset((size.width - side) / 2f, (size.height - side) / 2f), Size(side, side))
        }
        if (!spec.filled) drawContent()
    }

    /** Slow surface waves; a voice adds faster, deeper ones. */
    private fun breathe(look: BubbleLook, spec: BubbleElement) {
        val level = spec.motion.level.coerceIn(0f, 1f)
        val calm = if (spec.flowing && !spec.filled) CALM else 0f
        val t = look.time
        look.wobble[0] = calm * sin(t * 1.1f + spec.seed) + level * LOUD * sin(t * 13f)
        look.wobble[1] = calm * sin(t * 0.9f + spec.seed * 2f) + level * LOUD * sin(t * 11f + 1f)
        look.wobble[2] = calm * 0.6f * sin(t * 1.7f + spec.seed) + level * LOUD * 0.7f * sin(t * 17f + 2f)
        look.wobble[3] = calm * 0.6f * sin(t * 1.4f + 3f) + level * LOUD * 0.7f * sin(t * 19f)
    }

    private companion object {
        const val CALM = 0.009f
        const val LOUD = 0.02f
    }
}
