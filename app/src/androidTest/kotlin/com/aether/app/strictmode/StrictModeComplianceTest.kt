package com.aether.app.strictmode

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aether.app.MainActivity
import com.aether.app.debug.DebugDiagnosticsInitializer
import com.aether.app.debug.ViolationLog
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 190 — cold launch, recreation and idle on the real graph must produce zero StrictMode violations that pass
 * through Aether code (anywhere in the process run) and zero main-thread stalls detected by the ANR watchdog while it
 * runs.
 */
@RunWith(AndroidJUnit4::class)
class StrictModeComplianceTest {
    @Test
    fun launchAndIdleProduceNoViolationsFromAetherCode() {
        // Stalls are judged for this launch only: other tests in the same instrumentation process (store screenshots
        // rendering heavy scenes on the emulator's software GPU) may have blocked the main thread before it started.
        val earlier = ViolationLog.all().size
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.recreate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            SystemClock.sleep(SETTLE_MS)
        }
        val ours = ViolationLog.fromAetherCode().filterNot { it.type == DebugDiagnosticsInitializer.ANR_TYPE }
        assertTrue("StrictMode violations in Aether code: $ours", ours.isEmpty())
        val stalls = ViolationLog.all().drop(earlier).filter { it.type == DebugDiagnosticsInitializer.ANR_TYPE }
        assertTrue("main thread stalls: $stalls", stalls.isEmpty())
    }

    private companion object {
        const val SETTLE_MS = 3_000L
    }
}
