package com.aether.feature.chat.screenshots

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.feature.chat.conversation.ComposerUi
import com.aether.feature.chat.conversation.ConversationUiState
import com.aether.feature.chat.conversation.PinnedUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.ReactionPillUi
import com.aether.feature.chat.model.ReplyPreviewUi
import com.aether.feature.chat.model.TimelineItem
import com.aether.feature.chat.testing.BASE_MILLIS
import com.aether.feature.chat.testing.ConversationUnderTest
import com.aether.feature.chat.testing.RecordingCommands
import com.aether.feature.chat.testing.baseState
import com.aether.feature.chat.testing.item
import com.aether.feature.chat.testing.message
import com.aether.feature.chat.testing.samplePoll
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Theme × direction variants of the conversation goldens (Pure Persian RTL). */
enum class ConversationVariant(val palette: AetherPalette, val locale: Locale = Locale.forLanguageTag("fa-IR")) {
    Light(AetherPalette.PorcelainStudio),
    Dark(AetherPalette.ObsidianVelvet),
    RtlPersian(AetherPalette.ObsidianVelvet),
}

/** Conversation states covered by the goldens (Phases 089–109). */
enum class ConversationScenario {
    /** Clustered bubbles, markdown, reactions, a poll, a thread chip, failed send, revoked message and dividers. */
    Timeline,

    /** Reply bar, typed text and the pinned-message banner. */
    ReplyingWithPin,

    /** Multi-select mode with the batch action bar. */
    Selection,
}

/**
 * Golden screenshots of the conversation screen. Record with `./gradlew :feature:chat:recordRoborazziDebug`, verify
 * with `:feature:chat:verifyRoborazziDebug`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class ConversationScreenshotTest(private val scenario: ConversationScenario, private val variant: ConversationVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Localized(variant.locale) {
                ConversationUnderTest(stateFor(scenario), rows, RecordingCommands(), palette = variant.palette)
            }
        }
        rule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        repeat(BACKGROUND_SETTLE_ROUNDS) {
            Thread.sleep(BACKGROUND_SETTLE_SLEEP_MILLIS)
            rule.mainClock.advanceTimeByFrame()
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("src/test/snapshots/conversation/${variant.name}/${scenario.name}.png")
    }

    private fun stateFor(scenario: ConversationScenario): ConversationUiState = when (scenario) {
        ConversationScenario.Timeline -> persianBaseState.copy(
            threadParticipants = persistentMapOf(POLL_ID to persistentListOf("آرش", "مریم")),
        )
        ConversationScenario.ReplyingWithPin -> persianBaseState.copy(
            composer = ComposerUi(
                text = "بسیار خوب، پس هماهنگ شدیم",
                replyTo = ReplyPreviewUi(
                    rows.messageId(2),
                    "سارا",
                    isOwn = false,
                    snippet = "امروز هنوز برای ناهار قرار داریم؟",
                    kind = MessageKind.TEXT,
                ),
            ),
            pinned = persistentListOf(PinnedUi(rows.messageId(1), "نشست به ساعت ۳ پس‌ازظهر جابه‌جا شد", MessageKind.TEXT)),
        )
        ConversationScenario.Selection -> persianBaseState.copy(selection = persistentSetOf(rows.messageId(3), rows.messageId(5)))
    }

    companion object {
        private const val SETTLE_MILLIS = 2_000L
        private const val BACKGROUND_SETTLE_ROUNDS = 8
        private const val BACKGROUND_SETTLE_SLEEP_MILLIS = 40L
        private const val DAY_MILLIS = 86_400_000L

        private val persianBaseState = baseState.copy(
            header = baseState.header?.copy(title = "سارا"),
        )

        private val persianPoll = samplePoll().copy(
            question = "ناهار کجا برویم؟",
            options = persistentListOf(
                com.aether.feature.chat.model.PollOptionUi(0, "چلوکباب", 2, 2 / 3f, selectedBySelf = true, isCorrect = false),
                com.aether.feature.chat.model.PollOptionUi(1, "آش رشته", 1, 1 / 3f, selectedBySelf = false, isCorrect = false),
            ),
        )

        private val POLL_ID = message(4).id

        /** Newest first, as the reverse timeline expects. */
        private val rows: List<TimelineItem> = listOf(
            item(
                message(
                    8,
                    outgoing = true,
                    body = "به‌محض بازگشت شبکه دوباره فرستاده می‌شود",
                    failed = true,
                    tick = MessageTickStatus.Failed,
                ),
            ),
            item(message(7, outgoing = true, body = "آنجا می‌بینمت", tick = MessageTickStatus.Read)),
            item(message(6, outgoing = true, body = "**عالیه**، میز برای _سه نفر_ آماده می‌کنم", tick = MessageTickStatus.Read)),
            item(message(5, revoked = true, body = null)),
            item(message(4, kind = MessageKind.POLL, body = null, poll = persianPoll, threadReplies = 2)),
            TimelineItem.UnreadDivider(4),
            item(
                message(
                    3,
                    outgoing = true,
                    body = "فردا برای ناهار چطوره؟ ساعت `۱۲:۳۰` برای من خوبه",
                    reactions = persistentListOf(ReactionPillUi("👍", 2, includesSelf = false, pending = false)),
                    tick = MessageTickStatus.Delivered,
                ),
            ),
            item(message(2, body = "امروز هنوز برای ناهار قرار داریم؟", edited = true)),
            item(message(1, body = "نشست به ساعت ۳ پس‌ازظهر جابه‌جا شد", starred = true)),
            TimelineItem.DayDivider((BASE_MILLIS - DAY_MILLIS) / DAY_MILLIS),
        )

        private fun List<TimelineItem>.messageId(n: Int): String = message(n).id

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> = ConversationScenario.entries.flatMap { scenario ->
            ConversationVariant.entries.map { arrayOf(scenario, it) }
        }
    }
}

/** Swaps in a Persian RTL context/configuration so layout runs right-to-left. */
@Composable
private fun Localized(locale: Locale, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val localized = remember(locale, baseConfiguration) {
        val config = Configuration(baseConfiguration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        baseContext.createConfigurationContext(config) to config
    }
    CompositionLocalProvider(
        LocalContext provides localized.first,
        LocalConfiguration provides localized.second,
        LocalLayoutDirection provides LayoutDirection.Rtl,
        content = content,
    )
}
