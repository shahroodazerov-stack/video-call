package com.aether.core.designsystem.physics

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One floating bubble. Positions are pixels from the top left of the pool. */
class BubbleBody internal constructor(
    val radius: Float,
    internal val homeX: Float,
) {
    var x: Float = homeX
        internal set
    var y: Float = 0f
        internal set
    var vx: Float = 0f
        internal set
    var vy: Float = 0f
        internal set

    /** Strength of the latest bump, decaying to zero; the drawing turns it into a wobble. */
    var bump: Float = 0f
        internal set
    var bumpX: Float = 0f
        internal set
    var bumpY: Float = 0f
        internal set
    internal var held = false
    internal var pullX = 0f
    internal var pullY = 0f
}

/**
 * Bubbles floating in a shallow pool: they are drawn together like bubbles on water, push each other apart when they
 * touch, bounce softly off the edges and slosh when the phone tilts. The class knows nothing about Compose.
 */
class BubbleWorld(private val width: Float, private val height: Float, private val gap: Float) {
    private val bodies = mutableListOf<BubbleBody>()
    val all: List<BubbleBody> get() = bodies

    /** Called with the speed of every contact that is hard enough to feel. */
    var onBump: (Float) -> Unit = {}
    private var leftover = 0f

    /** Adds a bubble that likes to float around [homeX]. */
    fun add(radius: Float, homeX: Float, y: Float): BubbleBody {
        val fit = min(radius, min(width, height) / 2f)
        val body = BubbleBody(fit, homeX.coerceIn(fit, max(fit, width - fit)))
        body.y = y.coerceIn(fit, max(fit, height - fit))
        bodies += body
        return body
    }

    /** Lets the pool come to rest at once; used for the first frame and when motion is reduced. */
    fun settle(steps: Int = SETTLE_STEPS) {
        val listener = onBump
        onBump = {}
        repeat(steps) { tick(0f, 0f) }
        bodies.forEach {
            it.vx = 0f
            it.vy = 0f
            it.bump = 0f
        }
        onBump = listener
    }

    /** True once nothing moves enough to be seen, so the caller may stop asking for frames. */
    fun isStill(): Boolean = bodies.none { it.held || abs(it.vx) + abs(it.vy) > STILL_SPEED || it.bump > STILL_BUMP }

    /** Advances by [seconds] in fixed steps. [tiltX] and [tiltY] are the light's tilt, in `[-1, 1]`. */
    fun advance(seconds: Float, tiltX: Float, tiltY: Float) {
        leftover = min(leftover + seconds, MAX_BACKLOG)
        while (leftover >= STEP) {
            tick(tiltX, tiltY)
            leftover -= STEP
        }
    }

    fun grab(body: BubbleBody) {
        body.held = true
        body.pullX = body.x
        body.pullY = body.y
    }

    /** Moves the point the held bubble hangs on. */
    fun pull(body: BubbleBody, x: Float, y: Float) {
        body.pullX = x.coerceIn(body.radius, max(body.radius, width - body.radius))
        body.pullY = y.coerceIn(body.radius, max(body.radius, height - body.radius))
    }

    fun letGo(body: BubbleBody, velocityX: Float, velocityY: Float) {
        body.held = false
        body.vx = velocityX.coerceIn(-MAX_SPEED, MAX_SPEED)
        body.vy = velocityY.coerceIn(-MAX_SPEED, MAX_SPEED)
    }

    /** A gust through the whole pool, for example from a scrolling list; heavy bubbles take less of it. */
    fun gust(velocityX: Float, velocityY: Float) {
        bodies.forEach {
            if (!it.held) {
                val share = lightness(it)
                it.vx = (it.vx + velocityX * share).coerceIn(-MAX_SPEED, MAX_SPEED)
                it.vy = (it.vy + velocityY * share).coerceIn(-MAX_SPEED, MAX_SPEED)
            }
        }
    }

    private fun lightness(body: BubbleBody): Float = (REFERENCE_SHARE * height / body.radius).coerceIn(0.4f, 1.6f)

    private fun tick(tiltX: Float, tiltY: Float) {
        for (body in bodies) {
            if (body.held) {
                body.vx += ((body.pullX - body.x) * HOLD_STIFFNESS - body.vx * HOLD_DAMPING) * STEP
                body.vy += ((body.pullY - body.y) * HOLD_STIFFNESS - body.vy * HOLD_DAMPING) * STEP
            } else {
                val share = lightness(body)
                body.vx += ((body.homeX - body.x) * HOME_PULL + tiltX * SLOSH * width * share) * STEP
                body.vy += ((height / 2f - body.y) * CENTRE_PULL + tiltY * SLOSH * height * share) * STEP
                body.vx *= DRAG
                body.vy *= DRAG
            }
            body.x += body.vx * STEP
            body.y += body.vy * STEP
            body.bump *= BUMP_DECAY
        }
        repeat(CONTACT_PASSES) { separate() }
        bodies.forEach(::keepInside)
    }

    private fun separate() {
        for (i in bodies.indices) {
            for (j in i + 1 until bodies.size) touch(bodies[i], bodies[j])
        }
    }

    private fun touch(a: BubbleBody, b: BubbleBody) {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val reach = a.radius + b.radius + gap
        val square = dx * dx + dy * dy
        if (square >= reach * reach) return
        val distance = sqrt(square)
        // Two bubbles born on the same spot part sideways.
        val nx = if (distance > EPSILON) dx / distance else 1f
        val ny = if (distance > EPSILON) dy / distance else 0f
        val massA = a.radius * a.radius
        val massB = b.radius * b.radius
        val total = massA + massB
        val overlap = (reach - distance) * SOFTNESS
        a.x -= nx * overlap * massB / total
        a.y -= ny * overlap * massB / total
        b.x += nx * overlap * massA / total
        b.y += ny * overlap * massA / total
        val closing = (b.vx - a.vx) * nx + (b.vy - a.vy) * ny
        if (closing >= 0f) return
        val impulse = -(1f + BOUNCE) * closing
        a.vx -= nx * impulse * massB / total
        a.vy -= ny * impulse * massB / total
        b.vx += nx * impulse * massA / total
        b.vy += ny * impulse * massA / total
        val speed = -closing
        if (speed > FELT_SPEED) {
            wobble(a, nx, ny, speed)
            wobble(b, -nx, -ny, speed)
            onBump(min(speed / MAX_SPEED, 1f))
        }
    }

    private fun keepInside(body: BubbleBody) {
        val right = max(body.radius, width - body.radius)
        val bottom = max(body.radius, height - body.radius)
        if (body.x < body.radius || body.x > right) {
            wall(body, if (body.x < body.radius) -1f else 1f, 0f, abs(body.vx))
            body.x = body.x.coerceIn(body.radius, right)
            body.vx *= -BOUNCE
        }
        if (body.y < body.radius || body.y > bottom) {
            wall(body, 0f, if (body.y < body.radius) -1f else 1f, abs(body.vy))
            body.y = body.y.coerceIn(body.radius, bottom)
            body.vy *= -BOUNCE
        }
    }

    private fun wall(body: BubbleBody, nx: Float, ny: Float, speed: Float) {
        if (speed <= FELT_SPEED) return
        wobble(body, nx, ny, speed)
        onBump(min(speed / MAX_SPEED, 1f))
    }

    private fun wobble(body: BubbleBody, nx: Float, ny: Float, speed: Float) {
        body.bump = max(body.bump, min(speed / LOUDEST_BUMP, 1f))
        body.bumpX = nx
        body.bumpY = ny
    }

    private companion object {
        const val STEP = 1f / 120f
        const val MAX_BACKLOG = 0.1f
        const val SETTLE_STEPS = 420
        const val CONTACT_PASSES = 4
        const val HOME_PULL = 5.5f
        const val CENTRE_PULL = 9f
        const val SLOSH = 7f
        const val DRAG = 0.982f
        const val BOUNCE = 0.52f
        const val SOFTNESS = 0.55f
        const val HOLD_STIFFNESS = 520f
        const val HOLD_DAMPING = 34f
        const val MAX_SPEED = 5_200f
        const val FELT_SPEED = 90f
        const val LOUDEST_BUMP = 1_600f
        const val BUMP_DECAY = 0.965f
        const val STILL_SPEED = 1.2f
        const val STILL_BUMP = 0.01f
        const val EPSILON = 0.001f
        const val REFERENCE_SHARE = 0.22f
    }
}
