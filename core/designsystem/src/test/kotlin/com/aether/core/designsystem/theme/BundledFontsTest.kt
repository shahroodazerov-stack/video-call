package com.aether.core.designsystem.theme

import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.R
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BundledFontsTest {

    @Test
    fun allBundledFontsResolve() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        listOf(
            R.font.vazirmatn_regular,
            R.font.vazirmatn_medium,
            R.font.vazirmatn_semibold,
            R.font.vazirmatn_bold,
            R.font.jetbrains_mono_regular,
            R.font.jetbrains_mono_medium,
        ).forEach { id ->
            val typeface: Typeface? = ResourcesCompat.getFont(context, id)
            assertNotNull("font $id failed to load", typeface)
        }
    }

    @Test
    fun oflLicensesAreShipped() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        listOf("licenses/Vazirmatn-OFL.txt", "licenses/JetBrainsMono-OFL.txt").forEach { path ->
            val text = context.assets.open(path).bufferedReader().use { it.readText() }
            assertTrue(text.contains("SIL Open Font License"))
        }
    }
}
