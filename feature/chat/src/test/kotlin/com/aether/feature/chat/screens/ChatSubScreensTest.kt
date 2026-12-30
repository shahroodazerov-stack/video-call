package com.aether.feature.chat.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherWallpaper
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.feature.chat.forward.ForwardScreen
import com.aether.feature.chat.forward.ForwardTargetUi
import com.aether.feature.chat.forward.ForwardUiState
import com.aether.feature.chat.info.ContactInfoScreen
import com.aether.feature.chat.info.ContactInfoUiState
import com.aether.feature.chat.info.RecentCallUi
import com.aether.feature.chat.info.RecentCallsCard
import com.aether.feature.chat.info.RecentCallsUi
import com.aether.feature.chat.info.SafetyNumberScreen
import com.aether.feature.chat.info.SafetyNumberUiState
import com.aether.feature.chat.info.ScanResult
import com.aether.feature.chat.info.SharedTab
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.scheduled.ScheduledScreen
import com.aether.feature.chat.scheduled.ScheduledUi
import com.aether.feature.chat.starred.ReminderUi
import com.aether.feature.chat.starred.StarredScreen
import com.aether.feature.chat.testing.message
import java.time.Instant
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Robolectric UI tests of forward (096), starred/reminders (097), contact info (098) and scheduled tray (104). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ChatSubScreensTest {
    @get:Rule
    val rule = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                CompositionLocalProvider(LocalAetherWallpaper provides WallpaperSettings(lowPower = true), content = content)
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun forwardPicksTargetsTogglesHideSenderAndSends() {
        val toggled = mutableListOf<String>()
        val hide = mutableListOf<Boolean>()
        var sent = 0
        val targets = persistentListOf(ForwardTargetUi("c1", "Alice", "alice"), ForwardTargetUi("c2", "Bob", "bob"))
        show {
            ForwardScreen(
                state = ForwardUiState(messageCount = 2, targets = targets, selected = persistentSetOf("c2")),
                onQuery = {},
                onToggle = { toggled += it },
                onHideSender = { hide += it },
                onSend = { sent++ },
                onBack = {},
            )
        }
        rule.onNodeWithText("Alice").assertIsDisplayed()
        rule.onNodeWithTag("forward-target-c1").performClick()
        rule.onNodeWithTag("forward-hide-sender").performClick()
        rule.onNodeWithTag("forward-send").assertIsEnabled().performClick()
        assertEquals(listOf("c1"), toggled)
        assertEquals(listOf(true), hide)
        assertEquals(1, sent)
    }

    @Test
    fun forwardSendIsDisabledWithoutATarget() {
        show {
            ForwardScreen(
                state = ForwardUiState(messageCount = 1, targets = persistentListOf(ForwardTargetUi("c1", "Alice", "alice"))),
                onQuery = {},
                onToggle = {},
                onHideSender = {},
                onSend = {},
                onBack = {},
            )
        }
        rule.onNodeWithTag("forward-send").assertIsNotEnabled()
    }

    @Test
    fun scheduledTraySendsNowAndDeletes() {
        val sentNow = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        show {
            ScheduledScreen(
                items = persistentListOf(ScheduledUi("s1", "Happy birthday!", Instant.parse("2026-05-02T09:00:00Z").toEpochMilli())),
                onSendNow = { sentNow += it },
                onReschedule = { _, _ -> },
                onEdit = { _, _ -> },
                onDelete = { deleted += it },
                onBack = {},
                now = { Instant.parse("2026-05-01T10:00:00Z") },
            )
        }
        rule.onNodeWithText("Happy birthday!").assertIsDisplayed()
        rule.onNodeWithTag("scheduled-send-s1").performClick()
        rule.onNodeWithTag("scheduled-delete-s1").performClick()
        assertEquals(listOf("s1"), sentNow)
        assertEquals(listOf("s1"), deleted)
    }

    @Test
    fun starredListsRemindersAndDeepLinksToTheBubble() {
        val opened = mutableListOf<Pair<String, String>>()
        val starred = message(3, body = "Flight AB123 lands 18:05", starred = true)
        show {
            val items = remember { flowOf(PagingData.from(listOf(starred))) }.collectAsLazyPagingItems()
            StarredScreen(
                items = items,
                reminders = persistentListOf(ReminderUi(
                    "r1",
                    "m1",
                    "c9",
                    "Call the bank",
                    Instant.parse("2026-05-01T18:00:00Z").toEpochMilli(),
                )),
                onOpen = { chat, id -> opened += chat to id },
                onUnstar = {},
                onCancelReminder = {},
                onBack = {},
            )
        }
        rule.onNodeWithText("Call the bank").assertIsDisplayed()
        rule.onNodeWithTag("reminder-r1").performClick()
        rule.onNodeWithTag("starred-${starred.id}").performClick()
        assertEquals(listOf("c9" to "m1", starred.chatId to starred.id), opened)
    }

    @Test
    fun contactInfoOpensSafetyNumberSetsTimerAndSwitchesTabs() {
        val navigated = mutableListOf<AetherDestination>()
        val timers = mutableListOf<Long?>()
        val tabs = mutableListOf<SharedTab>()
        show {
            val shared = remember { flowOf(PagingData.empty<MessageUiModel>()) }.collectAsLazyPagingItems()
            ContactInfoScreen(
                state = ContactInfoUiState(userId = "alice", name = "Alice", chatId = "c1", isVerified = false),
                shared = shared,
                onNavigate = { navigated += it },
                onTab = { tabs += it },
                onDisappearing = { timers += it },
                onBack = {},
            )
        }
        rule.onNodeWithTag("info-safety").performClick()
        rule.onNodeWithTag("info-timer").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("timer-3600").performClick()
        rule.waitForIdle()
        rule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("info-report"))
        rule.onNodeWithTag("info-report").performClick()
        rule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("tab-VOICE"))
        rule.onNodeWithTag("tab-VOICE").performClick()
        assertEquals(listOf(AetherDestination.SafetyNumber("alice"), AetherDestination.Report("alice", "c1")), navigated)
        assertEquals(listOf<Long?>(3_600L), timers)
        assertEquals(listOf(SharedTab.VOICE), tabs)
    }

    @Test
    fun safetyNumberShowsDigitsAndMarksVerified() {
        val verified = mutableListOf<Boolean>()
        show {
            SafetyNumberScreen(
                state = SafetyNumberUiState("Alice", persistentListOf("12345", "67890"), isVerified = false, loaded = true),
                onSetVerified = { verified += it },
                onBack = {},
            )
        }
        rule.onNodeWithText("12345").assertIsDisplayed()
        rule.onNodeWithTag("safety-toggle").performClick()
        assertEquals(listOf(true), verified)
    }

    @Test
    fun safetyNumberShowsTheCodeAndOpensTheScanner() {
        val scans = mutableListOf<Unit>()
        show {
            SafetyNumberScreen(
                state = SafetyNumberUiState(
                    "Alice",
                    persistentListOf("12345"),
                    loaded = true,
                    qrText = "aether-sn:AAEC",
                    scanResult = ScanResult.MISMATCH,
                ),
                onSetVerified = {},
                onBack = {},
                onScan = { scans += Unit },
            )
        }
        rule.onNodeWithTag("safety-qr").assertExists()
        rule.onNodeWithTag("safety-scan-result").assertExists()
        rule.onNodeWithTag("safety-scan").performScrollTo().performClick()
        assertEquals(1, scans.size)
    }

    @Test
    fun scanningShowsTheCameraAndCanBeCancelled() {
        var closed = false
        show {
            SafetyNumberScreen(
                state = SafetyNumberUiState("Alice", persistentListOf("12345"), loaded = true, qrText = "aether-sn:AAEC", scanning = true),
                onSetVerified = {},
                onBack = {},
                onCloseScanner = { closed = true },
                scanner = { modifier -> Box(modifier) },
            )
        }
        rule.onNodeWithTag("safety-scanner").assertExists()
        rule.onNodeWithTag("safety-scan").assertDoesNotExist()
        rule.onNodeWithTag("safety-scan-cancel").performScrollTo().performClick()
        assertEquals(true, closed)
    }

    @Test
    fun recentCallsCallBackWithTheSameMedium() {
        val navigated = mutableListOf<AetherDestination>()
        val call = RecentCallUi("k1", incoming = true, missed = true, video = true, atMillis = 1_780_000_000_000L, durationSeconds = 0)
        show { RecentCallsCard(RecentCallsUi("c1", persistentListOf(call)), onNavigate = { navigated += it }) }
        rule.onNodeWithText("بی‌پاسخ").assertIsDisplayed()
        rule.onNodeWithTag("info-call-k1").performClick()
        assertEquals(listOf<AetherDestination>(AetherDestination.StartCall("c1", video = true)), navigated)
    }

    @Test
    fun recentCallsStayHiddenWithoutCalls() {
        show { RecentCallsCard(RecentCallsUi("c1"), onNavigate = {}) }
        rule.onNodeWithTag("info-calls").assertDoesNotExist()
    }
}
