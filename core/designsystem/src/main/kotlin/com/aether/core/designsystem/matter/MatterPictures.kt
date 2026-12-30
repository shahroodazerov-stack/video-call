package com.aether.core.designsystem.matter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import com.aether.core.designsystem.R
import com.aether.core.designsystem.avatar.Monogram

/** Bubbles as plain pictures, for places that take no drawing code: widgets and notifications. Call it off the main thread. */
object MatterPictures {
    /** An empty bubble, seen by daylight so that it stands on any background. */
    fun bubble(side: Int, seed: Float = 0f): Bitmap = MatterRaster.bubble(key(side, seed, filled = false))

    /** Someone's bubble: their initial on their pigment, under the film. */
    fun person(context: Context, id: String, name: String, side: Int): Bitmap {
        val pigment = Monogram.pigmentFor(id)
        val picture = createBitmap(side, side)
        val canvas = Canvas(picture)
        val radius = side / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = RadialGradient(
            side * POOL_X,
            side * POOL_Y,
            side * POOL_RADIUS,
            pigment.lit.toArgb(),
            pigment.ground.toArgb(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(radius, radius, radius - 1f, paint)
        paint.shader = null
        paint.color = Monogram.Ink.toArgb()
        paint.typeface = ResourcesCompat.getFont(context, R.font.lalezar)
        paint.textSize = side * LETTER
        paint.textAlign = Paint.Align.CENTER
        val letter = Monogram.letter(name)
        val bounds = Rect().also { paint.getTextBounds(letter, 0, letter.length, it) }
        canvas.drawText(letter, radius, radius - bounds.exactCenterY(), paint)
        val film = MatterRaster.bubble(key(side, pigment.seed, filled = true))
        canvas.drawBitmap(film, 0f, 0f, null)
        film.recycle()
        return picture
    }

    private fun key(side: Int, seed: Float, filled: Boolean) = BubbleKey(
        size = side,
        thickness = THICKNESS,
        seed = seed,
        lightZ = if (filled) BubbleLook.FACE_LIGHT else BubbleLook.HERO_LIGHT,
        filled = filled,
        daylight = false,
    )

    private const val THICKNESS = 0.42f
    private const val LETTER = 0.5f
    private const val POOL_X = 0.62f
    private const val POOL_Y = 0.78f
    private const val POOL_RADIUS = 0.66f
}
