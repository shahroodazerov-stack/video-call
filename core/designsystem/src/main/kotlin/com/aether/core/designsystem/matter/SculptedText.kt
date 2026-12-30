package com.aether.core.designsystem.matter

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.ceil

/**
 * Persian lettering inflated into solid, lit letters. It is for the few words that name a place (screen titles, a
 * greeting, a call timer); everything meant for reading stays flat.
 *
 * The word shrinks to fit the available width, answers touch like any other body, and reads as text to TalkBack.
 */
@Composable
fun SculptedText(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 46.sp,
    matter: Matter = AetherTheme.matter.mine,
    seed: Float = 0f,
    heading: Boolean = true,
    touchable: Boolean = true,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val style = AetherTheme.typography.sculpted.copy(fontSize = size, color = Color.White, textDirection = TextDirection.Content)
    val light = rememberStudioLight()
    val press = rememberPress()
    BoxWithConstraints(
        modifier.semantics {
            this.text = AnnotatedString(text)
            if (heading) heading()
        },
    ) {
        val limit = constraints.maxWidth
        val map = remember(text, style, density, limit) { Reliefs.obtain(text, style, density, limit, measurer) }
        val body = with(density) { Modifier.size(map.width.toDp(), map.height.toDp()) }
        val touch = if (touchable) {
            Modifier.squish(press, give = Give.Firm, haptic = HapticEvent.Tap, sound = TactileSound.Tap)
        } else {
            Modifier
        }
        Spacer(body.then(touch).drawBehind { with(MatterRenderer) { relief(map, matter, light, press, seed) } })
    }
}

/** The display face has both kinds of digits; the reading face of the app shows Persian ones for either, so this does too. */
internal object PersianDigits {
    fun of(text: String): String = if (text.none { it in '0'..'9' }) text else String(CharArray(text.length) { digit(text[it]) })

    private fun digit(c: Char): Char = if (c in '0'..'9') '\u06F0' + (c - '0') else c
}

/** Relief maps are pure functions of the lettering, so every screen that shows a word shares one. */
internal object Reliefs {
    private const val ENTRIES = 32
    private val MARGIN = 3.dp

    private data class Key(val text: String, val style: TextStyle, val density: Float, val scale: Float, val limit: Int)

    private val maps = LruCache<Key, ReliefMap>(ENTRIES)

    fun obtain(text: String, style: TextStyle, density: Density, limit: Int, measurer: TextMeasurer): ReliefMap {
        val key = Key(text, style, density.density, density.fontScale, limit)
        return maps.get(key) ?: sculpt(text, style, density, limit, measurer).also { maps.put(key, it) }
    }

    private fun sculpt(text: String, style: TextStyle, density: Density, limit: Int, measurer: TextMeasurer): ReliefMap {
        val margin = with(density) { MARGIN.roundToPx() }
        val room = (limit - 2 * margin).coerceAtLeast(1)
        // The poster face draws the ellipsis character as a single dot.
        val lettering = PersianDigits.of(text).replace("\u2026", "...")
        var layout = measurer.measure(lettering, style, density = density, maxLines = 1, softWrap = false)
        if (layout.size.width > room) {
            val fitted = style.copy(fontSize = style.fontSize * (room.toFloat() / layout.size.width))
            layout = measurer.measure(lettering, fitted, density = density, maxLines = 1, softWrap = false)
        }
        return render(layout, margin)
    }

    private fun render(layout: TextLayoutResult, margin: Int): ReliefMap {
        val width = ceil(layout.size.width + 2f * margin).toInt().coerceAtLeast(1)
        val height = ceil(layout.size.height + 2f * margin).toInt().coerceAtLeast(1)
        val image = ImageBitmap(width, height)
        val canvas = Canvas(image)
        canvas.translate(margin.toFloat(), margin.toFloat())
        TextPainter.paint(canvas, layout)
        val pixels = IntArray(width * height)
        val bitmap: Bitmap = image.asAndroidBitmap()
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) pixels[i] = pixels[i] ushr 24
        bitmap.recycle()
        return Inflater.inflate(pixels, width, height)
    }
}
