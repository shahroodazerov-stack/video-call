package com.aether.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.util.regex.Pattern

/**
 * The app side of the fixture is `com.aether.app.benchmark.BenchmarkCorpus` (nonMinifiedRelease / benchmarkRelease
 * builds only); the action and chat ids below mirror it.
 */
object BenchmarkFixture {
    /** nonMinifiedRelease and benchmarkRelease keep the release application id (no suffix). */
    const val PACKAGE = "com.aether.messenger"
    private const val RECEIVER = "com.aether.app.benchmark.BenchmarkFixtureReceiver"
    private const val ACTION_SEED = "com.aether.benchmark.action.SEED"
    const val PROFILE_CHAT_ID = "01BENCH0000000000000001000"
    const val SCROLL_CHAT_ID = "01BENCH0000000000000010000"

    private val SEED_RESULT = Regex("""data="(seeded|present)"""")
    private const val SEED_ATTEMPTS = 3
    private val RUNTIME_PERMISSIONS = listOf(
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.RECORD_AUDIO",
        "android.permission.CAMERA",
    )

    /**
     * Seeds the corpus once per install (idempotent) and pre-grants runtime permissions so no system dialog covers
     * the UI. Runs from the instrumentation, outside measured blocks; cold-start iterations kill the process anyway.
     */
    fun prepare() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        RUNTIME_PERMISSIONS.forEach { device.executeShellCommand("pm grant $PACKAGE $it") }
        val command = "am broadcast -a $ACTION_SEED -n $PACKAGE/$RECEIVER --include-stopped-packages"
        val output = (1..SEED_ATTEMPTS).asSequence()
            .map { device.executeShellCommand(command) }
            .firstOrNull { SEED_RESULT.containsMatchIn(it) }
        check(output != null) { "benchmark corpus was not seeded; is this a benchmarkRelease/nonMinifiedRelease build?" }
    }

    /**
     * Answers "Wait" on any "<app> isn't responding" dialog. A loaded CI emulator shows one for its own launcher now
     * and then, over everything, and the journey's next element then never appears. Returns whether one was shown.
     */
    fun dismissNotResponding(device: UiDevice): Boolean {
        var dismissed = false
        repeat(MAX_NOT_RESPONDING_DIALOGS) {
            val wait = device.findObject(By.res("android", "aerr_wait")) ?: return dismissed
            try {
                wait.click()
            } catch (expected: StaleObjectException) {
                // The dialog closed by itself between finding the button and the click: nothing left to answer.
            }
            device.waitForIdle()
            dismissed = true
        }
        return dismissed
    }

    private const val MAX_NOT_RESPONDING_DIALOGS = 3
}

private const val UI_TIMEOUT_MS = 10_000L
private const val FLING_PASSES = 3

private fun MacrobenchmarkScope.find(tag: String): UiObject2 {
    val shown = device.wait(Until.hasObject(By.res(tag)), UI_TIMEOUT_MS) ||
        BenchmarkFixture.dismissNotResponding(device) && device.wait(Until.hasObject(By.res(tag)), UI_TIMEOUT_MS)
    if (!shown) {
        // The window hierarchy is what a failed journey needs to be diagnosed; it lands in the CI artifact.
        InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { dir ->
            device.dumpWindowHierarchy(File(dir, "missing-$tag-window.xml"))
        }
        error("'$tag' did not appear")
    }
    return device.findObject(By.res(tag))
}

/**
 * Flings [listTag] with every touch inside the part of the list nothing covers. Home scrolls under a frosted top bar
 * (status bar + large title + tab pills, about a fifth of the screen) and the conversation under its header and
 * composer: a swipe that starts on one of those never reaches the list, so `fling(UP)` from the default margins
 * left Home scrolled down and the pinned rows off screen. The top margin clears [overlayTag] when it is shown.
 */
private fun MacrobenchmarkScope.flingList(listTag: String, direction: Direction, overlayTag: String? = null) {
    val list = find(listTag)
    val bounds = list.visibleBounds
    val height = bounds.height()
    val overlayBottom = overlayTag?.let { device.findObject(By.res(it))?.visibleBounds?.bottom } ?: bounds.top
    val top = maxOf((height * TOP_MARGIN).toInt(), overlayBottom - bounds.top + OVERLAY_CLEARANCE_PX)
        .coerceAtMost(height / 2)
    val side = bounds.width() / GESTURE_MARGIN_DIVISOR
    list.setGestureMargins(side, top, side, (height * BOTTOM_MARGIN).toInt())
    list.fling(direction)
    device.waitForIdle()
}

/** Waits until Home has rendered the hydrated chat list. */
fun MacrobenchmarkScope.waitForHome() {
    find("home-list")
}

/** Flings the chat list down and back up, so rows are composed, recycled and re-bound. */
fun MacrobenchmarkScope.scrollHome() {
    repeat(FLING_PASSES) { flingList(HOME_LIST, Direction.DOWN, HOME_TOP_BAR) }
    repeat(FLING_PASSES) { flingList(HOME_LIST, Direction.UP, HOME_TOP_BAR) }
}

/**
 * Opens a pinned fixture conversation from Home and waits for its timeline. Pinned chats sit at the top of the list,
 * which [scrollHome]'s flings do not always return to exactly, so the list is flung up until the row is on screen and
 * its centre, where the tap lands, is clear of the top bar drawn over the list.
 */
fun MacrobenchmarkScope.openChat(chatId: String) {
    val row = "home-row-$chatId"
    var flings = 0
    while (!isTappable(row) && flings < MAX_FLINGS_TO_ROW) {
        flingList(HOME_LIST, Direction.UP, HOME_TOP_BAR)
        flings++
    }
    find(row).click()
    find("timeline")
    device.waitForIdle()
}

private fun MacrobenchmarkScope.isTappable(row: String): Boolean {
    val centre = device.findObject(By.res(row))?.visibleCenter ?: return false
    val bar = device.findObject(By.res(HOME_TOP_BAR)) ?: return true
    return centre.y > bar.visibleBounds.bottom
}

/** The timeline is reverse-laid-out (newest at the bottom): flinging UP reveals older messages and pages them in. */
fun MacrobenchmarkScope.scrollConversation(passes: Int = FLING_PASSES) {
    repeat(passes) { flingList(TIMELINE, Direction.UP) }
    repeat(passes) { flingList(TIMELINE, Direction.DOWN) }
}

/** Types and sends a message; with no backend it stays queued in the outbox, which is the offline-first path. */
fun MacrobenchmarkScope.sendMessage(text: String) {
    find("composer-input").text = text
    find("composer-trailing").click()
    device.waitForIdle()
}

/**
 * Opens the voice-call screen from the conversation header and comes back. Without a backend the call cannot
 * connect, so the screen may close by itself; either way the conversation is shown again afterwards.
 */
fun MacrobenchmarkScope.openCallScreenAndBack() {
    check(device.wait(Until.hasObject(By.desc(VOICE_CALL)), UI_TIMEOUT_MS)) { "voice call button did not appear" }
    device.findObject(By.desc(VOICE_CALL)).click()
    device.wait(Until.gone(By.res("timeline")), CALL_SCREEN_TIMEOUT_MS)
    device.waitForIdle()
    navigateBackUntil("timeline")
}

fun MacrobenchmarkScope.backToHome() = navigateBackUntil("home-list")

private fun MacrobenchmarkScope.navigateBackUntil(tag: String) {
    repeat(MAX_BACK_PRESSES) {
        if (device.hasObject(By.res(tag))) return
        device.pressBack()
        device.wait(Until.hasObject(By.res(tag)), BACK_TIMEOUT_MS)
    }
    find(tag)
}

private val VOICE_CALL: Pattern = Pattern.compile("Voice call", Pattern.CASE_INSENSITIVE)
private const val GESTURE_MARGIN_DIVISOR = 5
private const val HOME_LIST = "home-list"
private const val HOME_TOP_BAR = "home-top-bar"
private const val TIMELINE = "timeline"

/** Fractions of the list height kept clear of touches: below the overlaid top bar, above the composer/nav bar. */
private const val TOP_MARGIN = 0.3f
private const val BOTTOM_MARGIN = 0.2f
private const val OVERLAY_CLEARANCE_PX = 48
private const val CALL_SCREEN_TIMEOUT_MS = 3_000L
private const val BACK_TIMEOUT_MS = 2_000L
private const val MAX_BACK_PRESSES = 3
private const val MAX_FLINGS_TO_ROW = 10
