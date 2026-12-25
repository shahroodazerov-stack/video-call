package com.aether.core.common.navigation

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AetherDestinationRoutesTest {
    private val json = Json

    private val all: List<AetherDestination> = listOf(
        AetherDestination.Onboarding,
        AetherDestination.PhoneAuth,
        AetherDestination.ProfileSetup,
        AetherDestination.EditProfile,
        AetherDestination.AddContact,
        AetherDestination.LinkDeviceScanner(fromSettings = true),
        AetherDestination.Home,
        AetherDestination.Search(chatId = "c1"),
        AetherDestination.Archived,
        AetherDestination.NewChat,
        AetherDestination.Chat("c1", focusMessageId = "m1", startVoiceNote = true),
        AetherDestination.Thread("c1", "m1"),
        AetherDestination.ContactInfo("u1"),
        AetherDestination.SafetyNumber("u1"),
        AetherDestination.SharedMedia("c1"),
        AetherDestination.StarredMessages,
        AetherDestination.ScheduledMessages("c1"),
        AetherDestination.Forward(listOf("m1", "m2")),
        AetherDestination.MediaViewer("c1", "m1"),
        AetherDestination.Camera(chatId = "c1", videoCircle = true),
        AetherDestination.CreateGroup,
        AetherDestination.GroupInfo("g1"),
        AetherDestination.GroupPermissions("g1"),
        AetherDestination.GroupInvite("g1"),
        AetherDestination.JoinGroup("invite"),
        AetherDestination.Communities,
        AetherDestination.Community("k1"),
        AetherDestination.CreateCommunity,
        AetherDestination.Channel("ch1"),
        AetherDestination.CreateChannel,
        AetherDestination.ShareLocation("c1"),
        AetherDestination.ShareContact("c1"),
        AetherDestination.CreateEvent("c1"),
        AetherDestination.CalendarEvent("c1", "m1"),
        AetherDestination.ChatMute("c1"),
        AetherDestination.ChatExport("c1"),
        AetherDestination.CallHistory,
        AetherDestination.ActiveCall("call1"),
        AetherDestination.StartCall("c1", video = true),
        AetherDestination.NewCallLink,
        AetherDestination.JoinCallLink("token", "key"),
        AetherDestination.PushToTalk("c1"),
        AetherDestination.Stories,
        AetherDestination.StoryViewer("u1", storyId = "s1"),
        AetherDestination.StoryCreator,
        AetherDestination.ChatPicker(voiceNote = true, chatId = "c1"),
        AetherDestination.Settings,
        AetherDestination.PrivacyDashboard,
        AetherDestination.SecurityCenter,
        AetherDestination.ThemeStudio,
        AetherDestination.ChatAppearance("c1"),
        AetherDestination.Notifications,
        AetherDestination.StorageAndData,
        AetherDestination.Backup,
        AetherDestination.LinkedDevices,
        AetherDestination.Language,
        AetherDestination.Accessibility,
        AetherDestination.Diagnostics,
        AetherDestination.NetworkLab,
    )

    @Test
    fun `every destination survives a type-safe route round trip`() {
        assertEquals(all.size, all.toSet().size)
        all.forEach { destination ->
            @Suppress("UNCHECKED_CAST")
            val serializer = serializer(destination.javaClass) as KSerializer<AetherDestination>
            val encoded = json.encodeToString(serializer, destination)
            assertEquals(destination, json.decodeFromString(serializer, encoded), encoded)
        }
    }

    @Test
    fun `optional arguments default to the plain screen`() {
        assertEquals(AetherDestination.Chat("c1"), json.decodeFromString(AetherDestination.Chat.serializer(), """{"chatId":"c1"}"""))
        assertEquals(null, AetherDestination.Search().chatId)
        assertEquals(false, AetherDestination.Camera().videoCircle)
        assertEquals(null, AetherDestination.StoryViewer("u1").storyId)
        assertEquals(AetherDestination.ChatPicker(false, null), AetherDestination.ChatPicker())
        assertEquals(false, AetherDestination.LinkDeviceScanner().fromSettings)
    }

    @Test
    fun `navigator default arguments do not pop to home`() {
        val calls = mutableListOf<Pair<AetherDestination, Boolean>>()
        val navigator = object : AetherNavigator {
            override fun navigate(destination: AetherDestination, popUpToHome: Boolean) {
                calls += destination to popUpToHome
            }

            override fun back() = Unit
        }
        navigator.navigate(AetherDestination.Home)
        navigator.navigate(AetherDestination.Settings, popUpToHome = true)
        assertEquals(listOf(AetherDestination.Home to false, AetherDestination.Settings to true), calls)
        assertTrue(AetherLinks.chat("c1", "m1").endsWith("c1?focusMessageId=m1"))
    }
}
