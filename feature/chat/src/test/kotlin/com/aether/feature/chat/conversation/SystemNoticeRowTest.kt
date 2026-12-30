package com.aether.feature.chat.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.conversation.components.SystemNoticeRow
import com.aether.feature.chat.model.GroupNoticeKind
import com.aether.feature.chat.model.GroupNoticeUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.NoticeRole
import com.aether.feature.chat.model.NoticeTarget
import com.aether.feature.chat.model.SecurityNoticeKind
import com.aether.feature.chat.model.SecurityNoticeUi
import com.aether.feature.chat.model.TimerNoticeUi
import com.aether.feature.chat.testing.message
import com.aether.feature.chat.ui.ChatFormatters
import java.time.ZoneId
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Timeline notices read in the reader's language, with "You" for the local user's own changes. */
@RunWith(RobolectricTestRunner::class)
class SystemNoticeRowTest {
    @get:Rule
    val rule = createComposeRule()

    private fun notice(n: Int, outgoing: Boolean, timer: TimerNoticeUi? = null, group: GroupNoticeUi? = null) =
        message(n, outgoing = outgoing, body = null, kind = MessageKind.SYSTEM).copy(timerNotice = timer, groupNotice = group)

    @Test
    fun noticesNameTheActorAndTheMembers() {
        val bob = NoticeTarget("bob", isSelf = false, name = "Bob")
        val me = NoticeTarget("me", isSelf = true, name = "me")
        val rows = listOf(
            notice(1, outgoing = true, timer = TimerNoticeUi(3_600)),
            notice(2, outgoing = false, timer = TimerNoticeUi(null)),
            notice(3, outgoing = false, group = GroupNoticeUi(GroupNoticeKind.ADDED, persistentListOf(me, bob))),
            notice(4, outgoing = true, group = GroupNoticeUi(GroupNoticeKind.ROLE_CHANGED, persistentListOf(bob), NoticeRole.ADMIN)),
            notice(5, outgoing = false, group = GroupNoticeUi(GroupNoticeKind.RENAMED, text = "Ops crew")),
            notice(6, outgoing = false, group = GroupNoticeUi(GroupNoticeKind.LEFT)),
            notice(7, outgoing = false).copy(securityNotice = SecurityNoticeUi(SecurityNoticeKind.CHANGED)),
            notice(8, outgoing = true).copy(senderName = "Bob", securityNotice = SecurityNoticeUi(SecurityNoticeKind.VERIFIED)),
        )
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                val formatters = ChatFormatters(LocalContext.current.resources, Locale.US, ZoneId.of("UTC"))
                Column { rows.forEach { SystemNoticeRow(it, formatters) } }
            }
        }
        listOf(
            "شما پیام‌های خودحذف‌شونده را روی ۱ ساعت تنظیم کردید",
            "Alice پیام‌های خودحذف‌شونده را خاموش کرد",
            "Alice، شما, Bob را افزود",
            "شما Bob را به نقش مدیر تغییر دادید",
            "Alice نام گروه را به «Ops crew» تغییر داد",
            "Alice گروه را ترک کرد",
            "شماره ایمنی شما با Alice تغییر کرد",
            "شماره ایمنی شما با Bob به‌عنوان تأییدشده ثبت شد",
        ).forEach { rule.onNodeWithText(it).assertIsDisplayed() }
    }
}
