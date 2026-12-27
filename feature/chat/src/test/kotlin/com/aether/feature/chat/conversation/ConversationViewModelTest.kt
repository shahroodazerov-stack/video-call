package com.aether.feature.chat.conversation

import androidx.lifecycle.SavedStateHandle
import androidx.paging.PagingData
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.FakeClock
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.sync.chat.ChatActivity
import com.aether.core.sync.chat.ChatPresence
import com.aether.core.sync.chat.ChatPrivacySettings
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.ChatSnapshot
import com.aether.core.sync.chat.EditResult
import com.aether.core.sync.chat.MentionCandidate
import com.aether.core.sync.chat.MessageReminderRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.OutgoingLinkPreview
import com.aether.core.sync.chat.OutgoingMention
import com.aether.core.sync.chat.PresenceRepository
import com.aether.core.sync.chat.ResolvedChatPrivacy
import com.aether.core.sync.chat.SafetyNumberRepository
import com.aether.core.sync.chat.SendOptions
import com.aether.core.sync.chat.SendResult
import com.aether.feature.chat.R
import com.aether.feature.chat.data.NetworkStatus
import com.aether.feature.chat.emoji.EmojiRepository
import com.aether.feature.chat.model.ReactionPillUi
import com.aether.feature.chat.testing.FakeQuickReactionStore
import com.aether.feature.chat.testing.MainDispatcherExtension
import com.aether.feature.chat.testing.message
import com.aether.feature.chat.testing.ulid
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.time.Instant
import java.util.concurrent.Executors
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(MainDispatcherExtension::class)
class ConversationViewModelTest {
    private val chatId: Ulid = ulid(50)
    private val clock = FakeClock(1_780_000_000_000L)
    private val chatEntity = ChatEntity(
        id = chatId,
        type = ChatType.DIRECT,
        peerUserId = "alice",
        unreadCount = 3,
        createdAt = Instant.ofEpochMilli(0),
        updatedAt = Instant.ofEpochMilli(0),
    )
    private val alice = UserEntity(
        id = "alice",
        displayName = "Alice",
        identityVerified = true,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )
    private val snapshot = MutableStateFlow<ChatSnapshot?>(ChatSnapshot(chatEntity, alice, null, 2))
    private val presenceState = MutableStateFlow(ChatPresence(
        online = true,
        lastSeenAt = Instant.ofEpochMilli(5_000),
        activities = mapOf("alice" to ChatActivity.TYPING),
    ))
    private val privacySettings = MutableStateFlow(ChatPrivacySettings())
    private val reactions = FakeQuickReactionStore()

    private val chats = mockk<ChatRepository>(relaxed = true) {
        every { observeChat(chatId) } returns snapshot
        every { observeDraft(chatId) } returns flowOf(null)
        every { observePinned(chatId) } returns flowOf(emptyList())
        every { observeUser(any()) } returns flowOf(alice)
        coEvery { selfUserId() } returns "me"
    }
    private val messages = mockk<MessageRepository>(relaxed = true) {
        every { observeScheduled(chatId) } returns flowOf(emptyList())
        every { observeThreadParticipants(chatId) } returns flowOf(mapOf(ulid(1) to listOf("bob", "carol", "dan", "erin")))
        every { timeline(chatId, any()) } returns flowOf(PagingData.empty())
        coEvery { send(any(), any(), any()) } returns SendResult(ulid(99))
    }
    private val presence = mockk<PresenceRepository>(relaxed = true) {
        every { observe(any(), any()) } returns presenceState
    }
    private val privacy = mockk<ResolvedChatPrivacy> { every { settings } returns privacySettings }
    private val reminders = mockk<MessageReminderRepository>(relaxed = true)

    private fun TestScope.viewModel(focus: String? = null, dispatchers: AetherDispatchers? = null): ConversationViewModel {
        val args = buildMap {
            put(ConversationViewModel.ARG_CHAT_ID, chatId.toString())
            focus?.let { put(ConversationViewModel.ARG_FOCUS, it) }
        }
        val vm = ConversationViewModel(
            SavedStateHandle(args),
            chats,
            messages,
            presence,
            reminders,
            privacy,
            reactions,
            mockk<EmojiRepository>(relaxed = true),
            NetworkStatus { MutableStateFlow(NetworkProfile.OFFLINE) },
            clock,
            mockk<SafetyNumberRepository>(relaxed = true),
            dispatchers ?: SingleAetherDispatchers(StandardTestDispatcher(testScheduler)),
            { url -> OutgoingLinkPreview(url, "Example", null, null) },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    @Test
    fun `picking a suggested member sends a mention`() = runTest {
        every { chats.observeChat(chatId) } returns flowOf(ChatSnapshot(chatEntity.copy(type = ChatType.GROUP), null, null, 3))
        every { chats.observeMentionCandidates(chatId) } returns flowOf(listOf(MentionCandidate("bob", "Bob Stone", null)))
        val vm = viewModel()
        vm.onTextChange("hi @bo")
        advanceUntilIdle()
        vm.pickMention(vm.uiState.value.composer.mentions.single())
        advanceUntilIdle()
        assertEquals("hi @Bob Stone ", vm.uiState.value.composer.text)
        vm.send()
        advanceUntilIdle()
        coVerify {
            messages.send(chatId, match { (it as OutgoingContent.Text).mentions == listOf(OutgoingMention(3, 10, "bob")) }, any())
        }
    }

    @Test
    fun `a typed link gets a card that is sent with it unless removed`() = runTest {
        val vm = viewModel()
        vm.onTextChange("see https://example.com/a.")
        advanceUntilIdle()
        assertEquals("https://example.com/a", vm.uiState.value.composer.linkPreview?.url)
        vm.send()
        advanceUntilIdle()
        coVerify { messages.send(chatId, match { (it as OutgoingContent.Text).preview?.url == "https://example.com/a" }, any()) }

        vm.onTextChange("https://example.com/b")
        advanceUntilIdle()
        vm.dismissLinkPreview()
        advanceUntilIdle()
        assertNull(vm.uiState.value.composer.linkPreview)
        vm.send()
        advanceUntilIdle()
        coVerify { messages.send(chatId, match { (it as OutgoingContent.Text).preview == null }, any()) }
    }

    @Test
    fun `header shows presence, verified shield, typing and offline state`() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        val state = vm.uiState.value
        val header = state.header!!
        assertEquals("Alice", header.title)
        assertTrue(header.online)
        assertEquals(5_000L, header.lastSeenMillis)
        assertTrue(header.isVerified)
        assertEquals(ChatActivity.TYPING, header.activities.values.single())
        assertTrue(state.isOffline)
        assertEquals(3, state.unreadCount)
        assertEquals(listOf("bob", "carol", "dan"), state.threadParticipants[ulid(1).toString()])
    }

    @Test
    fun `hiding your own last seen and online status hides other people's (reciprocity)`() = runTest {
        val vm = viewModel()
        privacySettings.value = ChatPrivacySettings(shareOnlineStatus = false, shareLastSeen = false)
        advanceUntilIdle()
        val header = vm.uiState.value.header!!
        assertFalse(header.online)
        assertNull(header.lastSeenMillis)
    }

    @Test
    fun `send writes text with reply, silent and schedule options then clears composer`() = runTest {
        val vm = viewModel()
        val target = message(3)
        vm.startReply(target)
        vm.onTextChange("hello")
        val at = Instant.ofEpochMilli(clock.nowMillis() + 3_600_000)
        vm.send(silent = true, scheduleAt = at, viewOnce = false)
        advanceUntilIdle()
        val options = slot<SendOptions>()
        coVerify { messages.send(chatId, OutgoingContent.Text("hello"), capture(options)) }
        assertEquals(Ulid.parse(target.id), options.captured.replyToMessageId)
        assertTrue(options.captured.silent)
        assertEquals(at, options.captured.scheduleAt)
        assertEquals("", vm.uiState.value.composer.text)
        assertNull(vm.uiState.value.composer.replyTo)
        coVerify { chats.saveDraft(chatId, "", null) }
    }

    @Test
    fun `typing publishes typing then idle`() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        vm.onTextChange("h")
        advanceUntilIdle()
        coVerify { presence.setOwnActivity("alice", ChatActivity.TYPING) }
        coVerify { presence.setOwnActivity("alice", ChatActivity.IDLE) }
    }

    @Test
    fun `edit saves through the repository and reports an expired window`() = runTest {
        coEvery { messages.edit(chatId, any(), "fixed") } returns EditResult.WINDOW_EXPIRED
        val vm = viewModel()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        vm.startEdit(message(1, outgoing = true, canEdit = true, body = "fxed"))
        advanceUntilIdle()
        assertEquals("fxed", vm.uiState.value.composer.text)
        vm.onTextChange("fixed")
        vm.send(false, null, false)
        advanceUntilIdle()
        coVerify { messages.edit(chatId, ulid(1), "fixed") }
        assertTrue(effects.contains(ConversationEffect.ShowMessage(R.string.chat_edit_window_expired)))
        assertNull(vm.uiState.value.composer.editing)
    }

    @Test
    fun `editing gives back what was being written`() = runTest {
        val vm = viewModel()
        vm.startReply(message(3))
        vm.onTextChange("half a thought")
        vm.startEdit(message(1, outgoing = true, canEdit = true, body = "old"))
        vm.cancelEdit()
        advanceUntilIdle()
        assertEquals("half a thought", vm.uiState.value.composer.text)
        assertEquals(ulid(3).toString(), vm.uiState.value.composer.replyTo?.messageId)
    }

    @Test
    fun `a message request holds sends and is accepted, or blocked and closed`() = runTest {
        snapshot.value = ChatSnapshot(chatEntity.copy(isRequest = true), alice.copy(isContact = false), null, 2)
        val vm = viewModel()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        advanceUntilIdle()
        assertTrue(vm.uiState.value.header!!.isRequest)
        vm.onTextChange("hello?")
        vm.send(false, null, false)
        advanceUntilIdle()
        coVerify(exactly = 0) { messages.send(any(), any(), any()) }

        vm.acceptRequest()
        advanceUntilIdle()
        coVerify { chats.acceptRequest(chatId) }

        vm.declineRequest(block = true)
        advanceUntilIdle()
        coVerify { chats.setBlocked("alice", true) }
        coVerify { chats.deleteRequest(chatId) }
        assertTrue(effects.contains(ConversationEffect.Close))
    }

    @Test
    fun `starting an edit outside the window is refused`() = runTest {
        val vm = viewModel()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        vm.startEdit(message(1, outgoing = true, canEdit = false))
        advanceUntilIdle()
        assertNull(vm.uiState.value.composer.editing)
        assertEquals(listOf<ConversationEffect>(ConversationEffect.ShowMessage(R.string.chat_edit_window_expired)), effects)
    }

    @Test
    fun `toggling a reaction adds and records it, or removes your own`() = runTest {
        val vm = viewModel()
        vm.toggleReaction(message(1), "🔥")
        advanceUntilIdle()
        coVerify { messages.react(chatId, ulid(1), "🔥", remove = false) }
        assertEquals(listOf("🔥"), reactions.recent.value)
        assertEquals("🔥", vm.uiState.value.recentEmoji.first())
        assertEquals("🔥", vm.uiState.value.quickBar[1])
        vm.toggleReaction(message(2, reactions = persistentListOf(ReactionPillUi("🔥", 1, includesSelf = true, pending = false))), "🔥")
        advanceUntilIdle()
        coVerify { messages.react(chatId, ulid(2), "🔥", remove = true) }
    }

    @Test
    fun `double tap uses the configurable quick reaction`() = runTest {
        val vm = viewModel()
        vm.setQuickReaction("😂")
        advanceUntilIdle()
        vm.quickReact(message(1))
        advanceUntilIdle()
        coVerify { messages.react(chatId, ulid(1), "😂", remove = false) }
        assertEquals("😂", vm.uiState.value.quickBar.first())
    }

    @Test
    fun `view once opens in the viewer and is consumed on close`() = runTest {
        val vm = viewModel()
        val secret = message(4, viewOnce = true)
        vm.openViewOnce(secret)
        advanceUntilIdle()
        assertEquals(secret.id, vm.uiState.value.viewOnce?.id)
        vm.closeViewOnce()
        advanceUntilIdle()
        assertNull(vm.uiState.value.viewOnce)
        coVerify { messages.consumeViewOnce(ulid(4)) }
        vm.openViewOnce(message(5, viewOnce = true, outgoing = true))
        advanceUntilIdle()
        assertNull(vm.uiState.value.viewOnce)
    }

    @Test
    fun `selection forward navigates, copy joins oldest first, star toggles`() = runTest {
        val vm = viewModel()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        val a = message(1, body = "first")
        val b = message(2, body = "second", starred = true)
        vm.toggleSelection(b.id)
        vm.toggleSelection(a.id)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isSelecting)
        vm.copySelected(listOf(b, a))
        advanceUntilIdle()
        assertEquals(ConversationEffect.CopyText("first\nsecond"), effects.last())
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isSelecting)
        vm.toggleSelection(a.id)
        vm.starSelected(listOf(a, b))
        advanceUntilIdle()
        coVerify { messages.setStarred(listOf(ulid(1)), true) }
        vm.forward(listOf(a.id, b.id))
        advanceUntilIdle()
        assertEquals(ConversationEffect.Navigate(AetherDestination.Forward(listOf(a.id, b.id))), effects.last())
    }

    @Test
    fun `read marking groups visible incoming messages per sender`() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        val newest = message(3, sender = "bob")
        vm.onReadUpTo(newest, listOf(message(1), message(2, sender = "bob"), newest))
        advanceUntilIdle()
        coVerify {
            chats.markRead(chatId, ulid(3), mapOf("alice" to listOf(ulid(1)), "bob" to listOf(ulid(2), ulid(3))))
        }
    }

    @Test
    fun `timeline pages are loaded and mapped off the main thread`() = runTest {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "paging-worker") }.asCoroutineDispatcher()
        val loadedOn = CompletableDeferred<String>()
        every { messages.timeline(chatId, any()) } returns flow {
            loadedOn.complete(Thread.currentThread().name.substringBefore(" @coroutine"))
            emit(PagingData.empty())
        }
        val test = StandardTestDispatcher(testScheduler)
        val lanes = object : AetherDispatchers {
            override val main = test
            override val io = test
            override val default = worker
            override val serial = test
        }
        val vm = viewModel(dispatchers = lanes)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.timeline.collect {} }
        var thread: String? = null
        repeat(LOAD_ATTEMPTS) {
            if (thread == null) {
                advanceUntilIdle()
                thread = withContext(Dispatchers.Default) { withTimeoutOrNull(LOAD_WAIT_MS) { loadedOn.await() } }
            }
        }
        worker.close()
        assertEquals("paging-worker", thread)
    }

    @Test
    fun `a large unread backlog anchors the pager at the first unread message`() = runTest {
        snapshot.value = ChatSnapshot(chatEntity.copy(unreadCount = 120), alice, null, 2)
        val vm = viewModel()
        advanceUntilIdle()
        assertEquals(119, vm.anchorPosition.value)
    }

    @Test
    fun `deep link focus re-anchors around the message and highlights it`() = runTest {
        coEvery { messages.timelinePositionOf(ulid(7)) } returns 300
        val vm = viewModel(focus = ulid(7).toString())
        val effect = vm.effect.first()
        assertEquals(ConversationEffect.ScrollToMessage(ulid(7).toString()), effect)
        assertEquals(300, vm.anchorPosition.value)
        assertEquals(ulid(7).toString(), vm.uiState.value.highlightedMessageId)
        advanceUntilIdle()
        assertNull(vm.uiState.value.highlightedMessageId)
    }

    @Test
    fun `pinning beyond five reports the eviction`() = runTest {
        coEvery { messages.pin(chatId, ulid(6)) } returns listOf(ulid(1))
        val vm = viewModel()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        vm.pin(message(6), true)
        advanceUntilIdle()
        assertEquals(ConversationEffect.ShowMessage(R.string.chat_pin_evicted), effects.single())
    }

    @Test
    fun `navigation effects for info, safety number, call, thread and scheduled tray`() = runTest {
        val vm = viewModel()
        advanceUntilIdle()
        val effects = mutableListOf<ConversationEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        vm.openInfo()
        vm.openSafetyNumber()
        vm.startCall(video = true)
        vm.openThread(message(1))
        vm.openScheduled()
        advanceUntilIdle()
        assertEquals(
            listOf(
                AetherDestination.ContactInfo("alice"),
                AetherDestination.SafetyNumber("alice"),
                AetherDestination.StartCall(chatId.toString(), true),
                AetherDestination.Thread(chatId.toString(), message(1).id),
                AetherDestination.ScheduledMessages(chatId.toString()),
            ),
            effects.map { (it as ConversationEffect.Navigate).destination },
        )
    }

    @Test
    fun `poll and checklist go through the repository`() = runTest {
        val vm = viewModel()
        val poll = OutgoingContent.Poll("Q", listOf("a", "b"), correctOptionIndex = 1)
        vm.sendContent(poll, false, null)
        vm.vote(message(1, poll = com.aether.feature.chat.testing.samplePoll()), setOf(1))
        advanceUntilIdle()
        coVerify { messages.send(chatId, poll, any()) }
        coVerify { messages.vote(chatId, ulid(90), setOf(1)) }
    }
}

private const val LOAD_ATTEMPTS = 100
private const val LOAD_WAIT_MS = 50L
