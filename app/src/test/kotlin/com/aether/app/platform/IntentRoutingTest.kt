package com.aether.app.platform

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import com.aether.app.BuildConfig
import com.aether.app.MainActivity
import com.aether.app.platform.share.SharedContent
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherLinks
import com.aether.core.webrtc.notification.CallIntents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every way into the app from outside (widgets, share sheet, Direct Share, links) lands on a typed destination. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class IntentRoutingTest {
    private val chat = PlatformFixtures.id(1).toString()

    @Test
    fun `tapping a missed call opens the call history`() {
        assertEquals(AetherDestination.CallHistory, MainActivity.destinationOf(Intent(CallIntents.ACTION_SHOW_HISTORY)))
    }

    @Test
    fun shareIntentsOpenThePickerWithTheDirectShareChatPreselected() {
        val plain = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hi")
        assertEquals(AetherDestination.ChatPicker(), MainActivity.destinationOf(plain))
        val direct = Intent(plain).putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, chat)
        assertEquals(AetherDestination.ChatPicker(chatId = chat), MainActivity.destinationOf(direct))
        val forged = Intent(plain).putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, "../../etc")
        assertEquals(AetherDestination.ChatPicker(), MainActivity.destinationOf(forged))
    }

    @Test
    fun answerInTheCallNotificationAnswers() {
        val call = Intent(CallIntents.ACTION_ANSWER).putExtra(CallIntents.EXTRA_CALL_ID, "c0ffee")
        assertEquals(AetherDestination.ActiveCall("c0ffee", answer = true), MainActivity.destinationOf(call))
        val shown = Intent(call).setAction(CallIntents.ACTION_SHOW_INCOMING)
        assertEquals(AetherDestination.ActiveCall("c0ffee"), MainActivity.destinationOf(shown))
    }

    @Test
    fun quickVoiceNoteRecordsIntoTheChosenChatOrAsksForOne() {
        val any = Intent(MainActivity.ACTION_QUICK_VOICE_NOTE)
        assertEquals(AetherDestination.ChatPicker(voiceNote = true), MainActivity.destinationOf(any))
        val one = Intent(any).putExtra(MainActivity.EXTRA_CHAT_ID, chat)
        assertEquals(AetherDestination.Chat(chat, startVoiceNote = true), MainActivity.destinationOf(one))
    }

    @Test
    fun viewIntentsFollowTheLinkGrammar() {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(AetherLinks.chat(chat)))
        assertEquals(AetherDestination.Chat(chat), MainActivity.destinationOf(view))
        val profile = Intent(Intent.ACTION_VIEW, Uri.parse(AetherLinks.profile(BuildConfig.AETHER_RP_ID, chat)))
        assertEquals(AetherDestination.ContactInfo(chat), MainActivity.destinationOf(profile))
        assertNull(MainActivity.destinationOf(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/u/$chat"))))
        assertNull(MainActivity.destinationOf(Intent(Intent.ACTION_VIEW, Uri.parse("aether://saved"))))
    }

    @Test
    fun launcherShortcutLinksMapOntoTheirScreens() {
        assertEquals(AetherDestination.NewChat, MainActivity.destinationOf(Intent(Intent.ACTION_VIEW, Uri.parse("aether://new-chat"))))
        assertEquals(AetherDestination.Camera(), MainActivity.destinationOf(Intent(Intent.ACTION_VIEW, Uri.parse("aether://camera"))))
        assertTrue(MainActivity.isSavedMessagesLink(Intent(Intent.ACTION_VIEW, Uri.parse("aether://saved"))))
        assertFalse(MainActivity.isSavedMessagesLink(Intent(Intent.ACTION_VIEW, Uri.parse("aether://camera"))))
        val invite = Intent(Intent.ACTION_VIEW, Uri.parse(AetherLinks.invite(BuildConfig.AETHER_RP_ID, INVITE)))
        assertEquals(AetherDestination.JoinGroup(INVITE), MainActivity.destinationOf(invite))
    }

    @Test
    fun sharedStreamsAreReadFromBothSendActions() {
        val one = Intent(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("content://media/external/images/9"))
        assertEquals(listOf("content://media/external/images/9"), SharedContent.fromIntent(one) { "image/jpeg" }?.items?.map { it.uri })
        val many = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(
            Intent.EXTRA_STREAM,
            arrayListOf(Uri.parse("content://a/1"), Uri.parse("file:///data/user/0/x/secret")),
        )
        val content = SharedContent.fromIntent(many) { "application/pdf" }
        assertEquals(listOf("content://a/1"), content?.items?.map { it.uri })
        assertEquals("application/pdf", content?.items?.single()?.mimeType)
        assertNull(SharedContent.fromIntent(Intent(Intent.ACTION_VIEW)) { null })
    }
}

/** A real-format group invite code (`<group>.<admin>.<token>`, see `GroupInvite`). */
private const val INVITE = "01J9Z3K4M5N6P7Q8R9S0T1V2W3.01J9Z3K4M5N6P7Q8R9S0T1V2AZ.q7Vd2xL0aT9cR4mNp1sWbg"
