package com.aether.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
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
}

private const val UI_TIMEOUT_MS = 10_000L
private const val FLING_PASSES = 3

private fun MacrobenchmarkScope.find(tag: String): UiObject2 {
    check(device.wait(Until.hasObject(By.res(tag)), UI_TIMEOUT_MS)) { "'$tag' did not appear" }
    return device.findObject(By.res(tag))
}

/** Waits until Home has rendered the hydrated chat list. */
fun MacrobenchmarkScope.waitForHome() {
    find("home-list")
}

/** Flings the chat list down and back up, so rows are composed, recycled and re-bound. */
fun MacrobenchmarkScope.scrollHome() {
    val list = find("home-list")
    list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
    repeat(FLING_PASSES) { list.fling(Direction.DOWN) }
    repeat(FLING_PASSES) { list.fling(Direction.UP) }
    device.waitForIdle()
}

/**
 * Opens a pinned fixture conversation from Home and waits for its timeline. Pinned chats sit at the top of the list,
 * which [scrollHome]'s flings do not always return to exactly, so the list is flung up until the row is on screen.
 */
fun MacrobenchmarkScope.openChat(chatId: String) {
    val row = "home-row-$chatId"
    var flings = 0
    while (!device.hasObject(By.res(row)) && flings < MAX_FLINGS_TO_ROW) {
        find("home-list").apply { setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR) }.fling(Direction.UP)
        device.waitForIdle()
        flings++
    }
    find(row).click()
    find("timeline")
    device.waitForIdle()
}

/** The timeline is reverse-laid-out (newest at the bottom): flinging UP reveals older messages and pages them in. */
fun MacrobenchmarkScope.scrollConversation(passes: Int = FLING_PASSES) {
    val timeline = find("timeline")
    timeline.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
    repeat(passes) { timeline.fling(Direction.UP) }
    repeat(passes) { timeline.fling(Direction.DOWN) }
    device.waitForIdle()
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
private const val CALL_SCREEN_TIMEOUT_MS = 3_000L
private const val BACK_TIMEOUT_MS = 2_000L
private const val MAX_BACK_PRESSES = 3
private const val MAX_FLINGS_TO_ROW = 10
