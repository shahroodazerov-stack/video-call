package com.aether.app.screenshots

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * Phase 197 — saves Play Store screenshots captured on a real device or emulator.
 *
 * Each capture is the whole display as the system composes it (status bar included), taken with
 * `UiAutomation.takeScreenshot()`, like fastlane Screengrab. Files land in the app's private
 * `files/store-screenshots/` directory as `NN_name.png`. `scripts/capture_store_screenshots.sh` clears the app's data
 * before the run (so stale captures never mix in) and pulls them with `run-as` into
 * `fastlane/metadata/android/en-US/images/phoneScreenshots/`.
 *
 * A capture is retried until the screen shows content: right after launch the compositor can still show a blank
 * window or the splash's solid background even though Compose already reports idle. A capture that stays blank fails
 * the test instead of writing an empty store image.
 */
object StoreScreenshots {
    const val DIRECTORY = "store-screenshots"
    private const val PNG_QUALITY = 100
    private const val CONTENT_TIMEOUT_MILLIS = 10_000L
    private const val RETRY_MILLIS = 250L
    private const val GRID = 24

    /** Distinct coarse colours a drawn screen shows at least (a blank or single-colour window shows one or two). */
    private const val MIN_DISTINCT_COLOURS = 6
    private const val COLOUR_BUCKET_SHIFT = 4
    private const val RGB_BUCKETS = 0x0F0F0F

    fun capture(name: String): File {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + CONTENT_TIMEOUT_MILLIS
        var bitmap = shoot(name)
        while (!hasContent(bitmap) && SystemClock.uptimeMillis() < deadline) {
            bitmap.recycle()
            SystemClock.sleep(RETRY_MILLIS)
            instrumentation.waitForIdleSync()
            bitmap = shoot(name)
        }
        val file = File(directory(), "$name.png")
        try {
            check(hasContent(bitmap)) { "$name stayed blank for ${CONTENT_TIMEOUT_MILLIS / 1000} s" }
            file.outputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, out)) { "PNG encoding failed" } }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun shoot(name: String): Bitmap {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        return checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "takeScreenshot returned null for $name" }
    }

    /** Samples a grid below the status bar and counts coarse colours; the app's drawn screens show many. */
    private fun hasContent(bitmap: Bitmap): Boolean {
        val colours = HashSet<Int>()
        val top = bitmap.height / GRID
        for (gy in 1 until GRID) {
            for (gx in 1 until GRID) {
                val x = gx * bitmap.width / GRID
                val y = top + gy * (bitmap.height - top) / GRID
                val pixel = bitmap.getPixel(x.coerceAtMost(bitmap.width - 1), y.coerceAtMost(bitmap.height - 1))
                colours += (pixel shr COLOUR_BUCKET_SHIFT) and RGB_BUCKETS
                if (colours.size >= MIN_DISTINCT_COLOURS) return true
            }
        }
        return false
    }

    private fun directory(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.filesDir, DIRECTORY).apply { mkdirs() }
    }
}
