package com.aether.benchmark

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Phase 186. The registered benchmarkRelease app (relay, sync and periodic work armed) is sent to the background,
 * the device is unplugged and forced into deep Doze for [windowMinutes], and then:
 * - `dumpsys power` must show no wake lock held by the app (a stuck wakelock fails the test);
 * - `dumpsys batterystats --checkin`, `dumpsys power`, `dumpsys alarm` and `dumpsys jobscheduler` are written to the
 *   test's additional output, where `scripts/battery_report.py` derives the wakelock time, wakeup alarms, jobs and
 *   the app's estimated drain extrapolated to 12 hours (budget < 1.5 %).
 *
 * The window defaults to 10 minutes (`-Pandroid.testInstrumentationRunnerArguments.aether.doze.windowMinutes=N`).
 */
@RunWith(JUnit4::class)
class DozeBatteryTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val windowMinutes = InstrumentationRegistry.getArguments().getString(WINDOW_ARG)?.toLongOrNull() ?: DEFAULT_WINDOW_MINUTES

    @Before
    fun setUp() {
        BenchmarkFixture.prepare()
        shell("am force-stop ${BenchmarkFixture.PACKAGE}")
        // A freshly booted emulator can still be asleep or on the keyguard, where the launch never surfaces.
        device.wakeUp()
        shell("wm dismiss-keyguard")
        val launched = (1..LAUNCH_ATTEMPTS).any { launchHome() }
        if (!launched) {
            InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { dir ->
                device.dumpWindowHierarchy(File(dir, "doze-launch-window.xml"))
            }
        }
        check(launched) { "Home did not appear" }
        // Let startup work (relay connect attempts, WorkManager scheduling) settle before measuring.
        Thread.sleep(SETTLE_MS)
        device.pressHome()
    }

    @After
    fun tearDown() {
        shell("dumpsys deviceidle unforce")
        shell("dumpsys battery reset")
        device.wakeUp()
    }

    @Test
    fun dozeLeavesNoWakelockAndRecordsDrain() {
        val uid = Regex("""uid:(\d+)""").find(shell("cmd package list packages -U ${BenchmarkFixture.PACKAGE}"))
            ?.groupValues?.get(1)
        checkNotNull(uid) { "uid of ${BenchmarkFixture.PACKAGE} not found" }
        shell("dumpsys batterystats --reset")
        shell("dumpsys battery unplug")
        device.sleep()
        shell("dumpsys deviceidle enable deep")
        shell("dumpsys deviceidle force-idle deep")
        Thread.sleep(windowMinutes * MILLIS_PER_MINUTE)

        val power = shell("dumpsys power")
        val outputs = mapOf(
            "doze-power.txt" to power,
            "doze-batterystats-checkin.txt" to shell("dumpsys batterystats --checkin"),
            "doze-alarm.txt" to shell("dumpsys alarm"),
            "doze-jobscheduler.txt" to shell("dumpsys jobscheduler ${BenchmarkFixture.PACKAGE}"),
            "doze-meta.txt" to "uid=$uid\nwindowMinutes=$windowMinutes\n",
        )
        InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { dir ->
            outputs.forEach { (name, text) -> File(dir, name).writeText(text) }
        }
        val held = heldWakeLocks(power, uid)
        assertEquals("wake locks still held by the app after $windowMinutes min of Doze: $held", emptyList<String>(), held)
    }

    /** Launches the app and waits for Home, answering any "isn't responding" dialog the emulator puts over it. */
    private fun launchHome(): Boolean {
        BenchmarkFixture.dismissNotResponding(device)
        shell("monkey -p ${BenchmarkFixture.PACKAGE} -c android.intent.category.LAUNCHER 1")
        val deadline = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (device.wait(Until.hasObject(By.res("home-list")), LAUNCH_POLL_MS)) return true
            BenchmarkFixture.dismissNotResponding(device)
        }
        return false
    }

    private fun shell(command: String): String = device.executeShellCommand(command)

    /** Lines of the "Wake Locks:" section of `dumpsys power` that belong to [uid]. */
    private fun heldWakeLocks(power: String, uid: String): List<String> {
        val section = power.substringAfter("Wake Locks:", "").substringBefore("Suspend Blockers:")
        return section.lines().map(String::trim).filter { it.contains("uid=$uid") || it.contains("uid=$uid ") }
    }

    private companion object {
        const val WINDOW_ARG = "aether.doze.windowMinutes"
        const val DEFAULT_WINDOW_MINUTES = 10L
        const val MILLIS_PER_MINUTE = 60_000L
        const val LAUNCH_TIMEOUT_MS = 45_000L
        const val LAUNCH_ATTEMPTS = 2
        const val LAUNCH_POLL_MS = 5_000L
        const val SETTLE_MS = 15_000L
    }
}
