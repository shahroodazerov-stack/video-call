package com.aether.core.media.editor

import android.graphics.Bitmap
import android.graphics.Color
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.media.image.BitmapLoader
import com.aether.core.media.storage.MediaWorkspace
import java.io.File
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoEditorTest {
    private val renderer = PhotoEditorRenderer(
        BitmapLoader { error("unused") },
        MediaWorkspace(File("build/tmp/editor-files"), File("build/tmp/editor-cache")),
        SingleAetherDispatchers(Dispatchers.Unconfined),
    )

    /** 200×100 image: left half checkerboard (high detail), right half solid blue. */
    private fun sample(): Bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply {
        for (y in 0 until 100) {
            for (x in 0 until 200) {
                setPixel(x, y, if (x >= 100) Color.BLUE else if ((x + y) % 2 == 0) Color.WHITE else Color.BLACK)
            }
        }
    }

    @Test
    fun aspectPresetFitsInsideCurrentCrop() {
        val sq = EditorGeometry.applyAspect(NRect.FULL, AspectPreset.SQUARE, 200, 100)
        assertEquals(0.25f, sq.left, 1e-4f)
        assertEquals(0.75f, sq.right, 1e-4f)
        assertEquals(1f, sq.height, 1e-4f)
        assertEquals(NRect.FULL, EditorGeometry.applyAspect(sq, AspectPreset.ORIGINAL, 200, 100))
        val wide = EditorGeometry.applyAspect(NRect.FULL, AspectPreset.SIXTEEN_NINE, 100, 100)
        assertEquals(1f, wide.width, 1e-4f)
        assertEquals(0.5625f, wide.height, 1e-4f)
    }

    @Test
    fun cropDragClampsAndKeepsRatio() {
        val moved = EditorGeometry.dragCrop(NRect(0.1f, 0.1f, 0.5f, 0.5f), EditorGeometry.ALL, 0.9f, -0.5f, null, 100, 100)
        assertEquals(NRect(0.6f, 0f, 1f, 0.4f), moved)
        val shrunk = EditorGeometry.dragCrop(NRect.FULL, EditorGeometry.RIGHT, -2f, 0f, null, 100, 100)
        assertEquals(EditorGeometry.MIN_SIZE, shrunk.width, 1e-4f)
        val locked = EditorGeometry.dragCrop(NRect.FULL, EditorGeometry.RIGHT or EditorGeometry.BOTTOM, -0.5f, 0f, 1f, 100, 100)
        assertEquals(locked.width, locked.height, 1e-4f)
    }

    @Test
    fun decimateKeepsEndpoints() {
        val pts = (0..100).map { NPoint(it / 1000f, 0f) }
        val out = EditorGeometry.decimate(pts, 0.01f)
        assertEquals(pts.first(), out.first())
        assertEquals(pts.last(), out.last())
        assertTrue(out.size in 10..12)
    }

    @Test
    fun historyUndoRedoAndRotation() {
        var h = EditorHistory()
        val doc = EditorDocument().withLayer(EditorLayer.Stamp("🔥", NPoint(0.2f, 0.1f)))
        h = h.push(doc)
        h = h.push(h.current.rotateClockwise())
        val stamp = h.current.layers.single() as EditorLayer.Stamp
        assertEquals(NPoint(0.9f, 0.2f), stamp.center)
        assertTrue(h.current.isEdited)
        h = h.undo()
        assertEquals(doc, h.current)
        h = h.redo()
        assertEquals(1, h.current.rotationQuarterTurns)
        assertFalse(h.push(h.current).canRedo)
        val fourTurns = (1..4).fold(EditorDocument(crop = NRect(0.1f, 0.2f, 0.5f, 0.6f))) { d, _ -> d.rotateClockwise() }
        assertEquals(NRect(0.1f, 0.2f, 0.5f, 0.6f).left, fourTurns.crop.left, 1e-5f)
        assertEquals(0, fourTurns.rotationQuarterTurns)
    }

    @Test
    fun hitTestFindsTopmostMovableLayer() {
        val doc = EditorDocument()
            .withLayer(EditorLayer.Stamp("A", NPoint(0.5f, 0.5f)))
            .withLayer(EditorLayer.Text("B", NPoint(0.52f, 0.5f), 0xFFFFFFFF))
        assertEquals(1, PhotoEditorState.hitTest(doc, NPoint(0.5f, 0.5f)))
        assertEquals(-1, PhotoEditorState.hitTest(doc, NPoint(0.1f, 0.1f)))
    }

    @Test
    fun pixelateBrushDestroysDetailUnderStrokeOnly() {
        val stroke = EditorLayer.Stroke(
            BrushKind.PIXELATE,
            persistentListOf(NPoint(0.05f, 0.5f), NPoint(0.45f, 0.5f)),
            0,
            widthFraction = 0.8f,
        )
        val out = renderer.flatten(sample(), EditorDocument(layers = persistentListOf(stroke)))
        // Under the stroke the 1-px checkerboard is replaced by flat 8-px cells: neighbours become equal.
        assertEquals(out.getPixel(40, 50), out.getPixel(41, 50))
        // Outside the stroke (solid blue half) pixels are untouched.
        assertEquals(Color.BLUE, out.getPixel(150, 50))
    }

    @Test
    fun blurBrushAveragesDetail() {
        val stroke = EditorLayer.Stroke(BrushKind.BLUR, persistentListOf(NPoint(0.25f, 0.5f)), 0, 0.6f)
        val out = renderer.flatten(sample(), EditorDocument(layers = persistentListOf(stroke)))
        val p = out.getPixel(50, 50)
        assertNotEquals(Color.WHITE, p)
        assertNotEquals(Color.BLACK, p)
    }

    @Test
    fun rotateThenCropProducesExpectedSize() {
        val doc = EditorDocument(rotationQuarterTurns = 1, crop = NRect(0f, 0f, 1f, 0.5f))
        val out = renderer.flatten(sample(), doc)
        assertEquals(100, out.width)
        assertEquals(100, out.height)
        // After a clockwise turn the solid-blue right half becomes the bottom half; the crop keeps the top (checker).
        assertNotEquals(Color.BLUE, out.getPixel(50, 10))
        val capped = renderer.flatten(sample(), EditorDocument(), maxEdge = 50)
        assertEquals(50, capped.width)
        assertEquals(25, capped.height)
    }

    @Test
    fun penAndTextDrawOnTop() {
        val doc = EditorDocument(
            layers = persistentListOf(
                EditorLayer.Stroke(BrushKind.PEN, persistentListOf(NPoint(0.55f, 0.5f), NPoint(0.95f, 0.5f)), 0xFFFF0000, 0.1f),
            ),
        )
        val out = renderer.flatten(sample(), doc)
        assertEquals(Color.RED, out.getPixel(150, 50))
        assertEquals(0xFF000000.toInt(), PhotoEditorRenderer.contrastingBackground(Color.WHITE))
        assertEquals(0xFFFFFFFF.toInt(), PhotoEditorRenderer.contrastingBackground(Color.BLACK))
    }

    @Test
    fun everyPaletteColourHasAName() {
        assertEquals(PhotoEditorState.PALETTE.size, PALETTE_NAMES.size)
    }
}
