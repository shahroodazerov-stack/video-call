package com.aether.feature.chat.screens

import androidx.lifecycle.SavedStateHandle
import androidx.paging.PagingData
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.fingerprint.SafetyNumber
import com.aether.core.crypto.fingerprint.VerificationResult
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.MessageReminderEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.database.relation.ChatListItem
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.ChatSnapshot
import com.aether.core.sync.chat.ForwardResult
import com.aether.core.sync.chat.MessageReminderRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.SafetyNumberRepository
import com.aether.core.sync.chat.SendOptions
import com.aether.feature.chat.data.MediaUploads
import com.aether.feature.chat.forward.ForwardViewModel
import com.aether.feature.chat.info.ContactInfoViewModel
import com.aether.feature.chat.info.RecentCallsViewModel
import com.aether.feature.chat.info.SafetyNumberQr
import com.aether.feature.chat.info.SafetyNumberViewModel
import com.aether.feature.chat.info.ScanResult
import com.aether.feature.chat.info.SharedMediaViewModel
import com.aether.feature.chat.info.SharedTab
import com.aether.feature.chat.scheduled.ScheduledViewModel
import com.aether.feature.chat.starred.StarredViewModel
import com.aether.feature.chat.testing.MainDispatcherExtension
import com.aether.feature.chat.testing.message
import com.aether.feature.chat.testing.ulid
import com.aether.feature.chat.thread.ThreadViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Instant
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/** Forward, scheduled tray, starred/reminders, thread, contact info and safety-number view models (Phases 096–106). */
@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(MainDispatcherExtension::class)
class ChatSubScreenViewModelsTest {
    private fun TestScope.testLanes() = SingleAetherDispatchers(StandardTestDispatcher(testScheduler))

    private val chats = mockk<ChatRepository>(relaxed = true) { coEvery { selfUserId() } returns "me"
        every { observeGroupsInCommon(any()) } returns flowOf(emptyList())
    }
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val eraser = mockk<ChatHistoryEraser>(relaxed = true)
    private val clock = FakeClock(1_780_000_000_000L)

    private fun TestScope.collect(flow: Flow<*>) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect {} }
    }

    private fun chat(n: Int, type: ChatType = ChatType.DIRECT, locked: Boolean = false, peer: String? = "u$n") = ChatEntity(
        id = ulid(n),
        type = type,
        peerUserId = peer,
        title = "Chat $n",
        isLocked = locked,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    private fun user(id: String, name: String, verified: Boolean = false) =
        UserEntity(id = id, displayName = name, identityVerified = verified, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH)

    private fun row(n: Int, body: String, scheduledAt: Instant? = null) = MessageWithRelations(
        MessageEntity(
            id = ulid(n),
            chatId = ulid(50),
            senderUserId = "me",
            isOutgoing = true,
            type = MessageType.TEXT,
            body = body,
            status = if (scheduledAt != null) MessageStatus.SCHEDULED else MessageStatus.SENT,
            timestamp = Instant.ofEpochMilli(1_000L * n),
            scheduledAt = scheduledAt,
        ),
        null, emptyList(), emptyList(), null, emptyList(), null, null, emptyList(), null, emptyList(), null,
    )

    @Test
    fun `forward lists writable chats, searches, hides the sender and enqueues media uploads`() = runTest {
        every { chats.observeChats() } returns flowOf(
            listOf(
                ChatListItem(chat(1), user("u1", "Alice"), null, null, null, null),
                ChatListItem(chat(2), user("u2", "Bob"), null, null, null, null),
                ChatListItem(chat(3, ChatType.CHANNEL, peer = null), null, null, null, null, null),
                ChatListItem(chat(4, locked = true), user("u4", "Locked"), null, null, null, null),
            ),
        )
        coEvery { messages.forward(any(), any(), any()) } returns ForwardResult(listOf(ulid(70)), listOf(ulid(71)))
        val uploads = mockk<MediaUploads>(relaxed = true)
        val vm = ForwardViewModel(
            SavedStateHandle(mapOf(ForwardViewModel.ARG_MESSAGE_IDS to arrayOf(ulid(10).toString(), ulid(11).toString()))),
            chats,
            messages,
            uploads,
        )
        collect(vm.state)
        var finished = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.finished.collect { finished = true } }
        advanceUntilIdle()
        assertEquals(listOf("Alice", "Bob"), vm.state.value.targets.map { it.title })
        assertEquals(2, vm.state.value.messageCount)
        vm.onQuery("bo")
        advanceUntilIdle()
        assertEquals(listOf("Bob"), vm.state.value.targets.map { it.title })
        assertFalse(vm.state.value.canSend)
        vm.toggle(ulid(2).toString())
        vm.setHideSender(true)
        advanceUntilIdle()
        assertTrue(vm.state.value.canSend)
        vm.send()
        advanceUntilIdle()
        coVerify { messages.forward(listOf(ulid(10), ulid(11)), listOf(ulid(2)), true) }
        verify { uploads.enqueue(listOf(ulid(71))) }
        assertTrue(finished)
    }

    @Test
    fun `forward accepts navigation arrays, lists and comma strings`() {
        val ids = listOf(ulid(1), ulid(2))
        val raw = ids.map(Ulid::toString)
        assertEquals(ids, ForwardViewModel.messageIdsOf(raw.toTypedArray()))
        assertEquals(ids, ForwardViewModel.messageIdsOf(raw))
        assertEquals(ids, ForwardViewModel.messageIdsOf(raw.joinToString(",")))
        assertEquals(emptyList<Ulid>(), ForwardViewModel.messageIdsOf(null))
    }

    @Test
    fun `scheduled tray is ordered by send time and edits, reschedules, sends now or deletes`() = runTest {
        val later = Instant.ofEpochMilli(9_000_000)
        val sooner = Instant.ofEpochMilli(5_000_000)
        every { messages.observeScheduled(ulid(50)) } returns flowOf(listOf(
            row(1, "later", later),
            row(2, "sooner", sooner),
            row(3, "sent"),
        ))
        val vm = ScheduledViewModel(SavedStateHandle(mapOf(ScheduledViewModel.ARG_CHAT_ID to ulid(50).toString())), messages)
        collect(vm.items)
        advanceUntilIdle()
        assertEquals(listOf("sooner", "later"), vm.items.value.map { it.text })
        val id = ulid(1).toString()
        vm.edit(id, "  fixed  ")
        vm.edit(id, "   ")
        vm.reschedule(id, sooner)
        vm.sendNow(id)
        vm.delete(id)
        advanceUntilIdle()
        coVerify(exactly = 1) { messages.editScheduled(ulid(1), any()) }
        coVerify { messages.editScheduled(ulid(1), "fixed") }
        coVerify { messages.reschedule(ulid(1), sooner) }
        coVerify { messages.sendScheduledNow(ulid(1)) }
        coVerify { messages.deleteForMe(listOf(ulid(1))) }
    }

    @Test
    fun `starred screen lists pending reminders soonest first and cancels or unstars`() = runTest {
        val reminders = mockk<MessageReminderRepository>(relaxed = true)
        every { reminders.observePending() } returns flowOf(
            listOf(
                MessageReminderEntity(ulid(30), ulid(2), Instant.ofEpochMilli(8_000), "w30", createdAt = Instant.EPOCH),
                MessageReminderEntity(ulid(31), ulid(1), Instant.ofEpochMilli(4_000), "w31", createdAt = Instant.EPOCH),
                MessageReminderEntity(ulid(32), ulid(9), Instant.ofEpochMilli(6_000), "w32", createdAt = Instant.EPOCH),
            ),
        )
        every { messages.observeMessage(ulid(1)) } returns flowOf(row(1, "first"))
        every { messages.observeMessage(ulid(2)) } returns flowOf(row(2, "second"))
        every { messages.observeMessage(ulid(9)) } returns flowOf(null)
        val vm = StarredViewModel(chats, messages, reminders, clock, testLanes())
        collect(vm.pendingReminders)
        advanceUntilIdle()
        assertEquals(listOf("first", "second"), vm.pendingReminders.value.map { it.snippet })
        assertEquals(ulid(50).toString(), vm.pendingReminders.value.first().chatId)
        vm.cancelReminder(ulid(31).toString())
        vm.unstar(ulid(2).toString())
        advanceUntilIdle()
        coVerify { reminders.cancel(ulid(31)) }
        coVerify { messages.setStarred(listOf(ulid(2)), false) }
    }

    @Test
    fun `thread shows its root and sends replies tagged with the thread root`() = runTest {
        every { messages.observeMessage(ulid(5)) } returns flowOf(row(5, "Root question"))
        val vm = ThreadViewModel(
            SavedStateHandle(mapOf(ThreadViewModel.ARG_CHAT_ID to ulid(50).toString(), ThreadViewModel.ARG_ROOT_ID to ulid(5).toString())),
            chats,
            messages,
            clock,
            mockk(relaxed = true),
            SingleAetherDispatchers(StandardTestDispatcher(testScheduler)),
        )
        collect(vm.state)
        advanceUntilIdle()
        assertEquals("Root question", vm.state.value.root?.body)
        vm.send()
        vm.startReply(message(6, body = "an answer"))
        vm.onTextChange("agreed")
        advanceUntilIdle()
        assertEquals(ulid(6).toString(), vm.state.value.composer.replyTo?.messageId)
        vm.send()
        advanceUntilIdle()
        coVerify(exactly = 1) { messages.send(any(), any(), any()) }
        coVerify {
            messages.send(ulid(50), OutgoingContent.Text("agreed"), SendOptions(replyToMessageId = ulid(6), threadRootId = ulid(5)))
        }
        assertEquals("", vm.state.value.composer.text)
    }

    @Test
    fun `thread replies are loaded and mapped off the main thread`() = runTest {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "thread-paging") }.asCoroutineDispatcher()
        val loadedOn = CompletableDeferred<String>()
        every { messages.thread(ulid(50), ulid(5)) } returns flow {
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
        val args = mapOf(ThreadViewModel.ARG_CHAT_ID to ulid(50).toString(), ThreadViewModel.ARG_ROOT_ID to ulid(5).toString())
        val vm = ThreadViewModel(SavedStateHandle(args), chats, messages, clock, mockk(relaxed = true), lanes)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.replies.collect {} }
        var thread: String? = null
        repeat(LOAD_ATTEMPTS) {
            if (thread == null) {
                advanceUntilIdle()
                thread = withContext(Dispatchers.Default) { withTimeoutOrNull(LOAD_WAIT_MS) { loadedOn.await() } }
            }
        }
        worker.close()
        assertEquals("thread-paging", thread)
    }

    @Test
    fun `contact info shows the profile, switches tabs and sets the disappearing timer on the direct chat`() = runTest {
        every { chats.observeUser("alice") } returns flowOf(user("alice", "Alice", verified = true))
        coEvery { chats.directChatWith("alice") } returns ulid(50)
        every { chats.observeChat(ulid(50)) } returns MutableStateFlow(
            ChatSnapshot(chat(50, peer = "alice").copy(disappearingTimerSeconds = 3_600), user("alice", "Alice"), null, 2),
        )
        val args = SavedStateHandle(mapOf(ContactInfoViewModel.ARG_USER_ID to "alice"))
        val vm = ContactInfoViewModel(args, chats, messages, clock, eraser, testLanes())
        collect(vm.state)
        advanceUntilIdle()
        val state = vm.state.value
        assertEquals("Alice", state.name)
        assertTrue(state.isVerified)
        assertEquals(3_600L, state.disappearingSeconds)
        assertEquals(ulid(50).toString(), state.chatId)
        vm.selectTab(SharedTab.VOICE)
        vm.setDisappearing(86_400)
        advanceUntilIdle()
        assertEquals(SharedTab.VOICE, vm.state.value.tab)
        coVerify { chats.setDisappearingTimer(ulid(50), 86_400) }
    }

    @Test
    fun `contact info secures, clears or deletes the direct chat and reports the deletion`() = runTest {
        every { chats.observeUser("alice") } returns flowOf(user("alice", "Alice"))
        coEvery { chats.directChatWith("alice") } returns ulid(50)
        coEvery { eraser.deleteChat(ulid(50)) } returns true
        val args = SavedStateHandle(mapOf(ContactInfoViewModel.ARG_USER_ID to "alice"))
        val vm = ContactInfoViewModel(args, chats, messages, clock, eraser, testLanes())
        advanceUntilIdle()
        vm.clearHistory()
        advanceUntilIdle()
        coVerify { eraser.clearHistory(ulid(50)) }
        vm.setScreenSecure(true)
        advanceUntilIdle()
        coVerify { chats.setScreenSecure(ulid(50), true) }
        vm.deleteChat()
        advanceUntilIdle()
        assertEquals(Unit, vm.deleted.first())
    }

    @Test
    fun `shared media titles the chat and switches tabs`() = runTest {
        every { chats.observeChat(ulid(50)) } returns MutableStateFlow(ChatSnapshot(chat(50).copy(title = "Climbers"), null, null, 5))
        val args = SavedStateHandle(mapOf(SharedMediaViewModel.ARG_CHAT_ID to ulid(50).toString()))
        val vm = SharedMediaViewModel(args, chats, messages, clock, testLanes())
        collect(vm.state)
        advanceUntilIdle()
        assertEquals("Climbers", vm.state.value.title)
        assertEquals(ulid(50).toString(), vm.state.value.chatId)
        vm.selectTab(SharedTab.DOCS)
        advanceUntilIdle()
        assertEquals(SharedTab.DOCS, vm.state.value.tab)
    }

    @Test
    fun `safety number shows twelve groups and toggles verification`() = runTest {
        val number = mockk<SafetyNumber> {
            every { displayGroups } returns List(12) { "%05d".format(it) }
            every { qrPayload() } returns byteArrayOf(0)
        }
        val safety = mockk<SafetyNumberRepository>(relaxed = true) { coEvery { safetyNumber("alice") } returns number }
        every { chats.observeUser("alice") } returns flowOf(user("alice", "Alice"))
        val vm = SafetyNumberViewModel(SavedStateHandle(mapOf(ContactInfoViewModel.ARG_USER_ID to "alice")), chats, safety)
        collect(vm.state)
        advanceUntilIdle()
        assertEquals(12, vm.state.value.groups.size)
        assertEquals("Alice", vm.state.value.name)
        vm.setVerified(true)
        advanceUntilIdle()
        coVerify { safety.setVerified("alice", true) }
    }

    @Test
    fun `scanning ignores foreign codes and reports the verification result`() = runTest {
        val payload = byteArrayOf(0, 1, 2, 3)
        val number = mockk<SafetyNumber> {
            every { displayGroups } returns List(12) { "%05d".format(it) }
            every { qrPayload() } returns payload
        }
        val safety = mockk<SafetyNumberRepository>(relaxed = true) {
            coEvery { safetyNumber("alice") } returns number
            coEvery { verifyScanned("alice", any()) } returns VerificationResult.MISMATCH
        }
        every { chats.observeUser("alice") } returns flowOf(user("alice", "Alice"))
        val vm = SafetyNumberViewModel(SavedStateHandle(mapOf(ContactInfoViewModel.ARG_USER_ID to "alice")), chats, safety)
        collect(vm.state)
        advanceUntilIdle()
        val qr = requireNotNull(vm.state.value.qrText)
        assertTrue(SafetyNumberQr.decode(qr)!!.contentEquals(payload))

        vm.setScanning(true)
        advanceUntilIdle()
        assertFalse(vm.onScanned("https://example.com"), "a non-Aether code keeps the camera open")
        assertTrue(vm.state.value.scanning)

        assertTrue(vm.onScanned(qr))
        advanceUntilIdle()
        assertFalse(vm.state.value.scanning)
        assertEquals(ScanResult.MISMATCH, vm.state.value.scanResult)
        coVerify { safety.verifyScanned("alice", match { it.contentEquals(payload) }) }
    }

    @Test
    fun `recent calls list the chat's latest calls`() = runTest {
        val chatId = ulid(40)
        coEvery { chats.directChatWith("alice") } returns chatId
        val missed = CallLogEntity(
            id = ulid(41),
            callId = "c1",
            chatId = chatId,
            peerUserId = "alice",
            direction = CallDirection.INCOMING,
            type = CallType.VIDEO,
            outcome = CallOutcome.MISSED,
            startedAt = Instant.ofEpochMilli(clock.nowMillis()),
        )
        val logs = mockk<CallLogDao> { every { observeForChat(chatId, any()) } returns flowOf(listOf(CallLogWithPeer(missed, null))) }
        val vm = RecentCallsViewModel(SavedStateHandle(mapOf(ContactInfoViewModel.ARG_USER_ID to "alice")), chats, logs)
        collect(vm.state)
        advanceUntilIdle()
        val call = vm.state.value.calls.single()
        assertEquals(chatId.toString(), vm.state.value.chatId)
        assertTrue(call.missed && call.incoming && call.video)
    }
}

private const val LOAD_ATTEMPTS = 100
private const val LOAD_WAIT_MS = 50L
