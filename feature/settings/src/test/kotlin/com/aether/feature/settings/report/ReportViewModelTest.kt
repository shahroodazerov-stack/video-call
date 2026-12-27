package com.aether.feature.settings.report

import androidx.lifecycle.SavedStateHandle
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.network.http.ApiException
import com.aether.core.network.report.ReportClient
import com.aether.core.network.report.ReportContext
import com.aether.core.network.report.ReportReason
import com.aether.core.network.report.UserReport
import com.aether.feature.settings.testing.MainDispatcherExtension
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class ReportViewModelTest {
    private val clock = mockk<Clock> { every { nowMillis() } returns 5_000 }
    private val ids = UlidGenerator(clock)
    private val chat = ids.next()
    private val now = Instant.ofEpochMilli(1_000)
    private val reports = mutableListOf<UserReport>()
    private val client = mockk<ReportClient> { coEvery { send(capture(reports)) } returns Unit }
    private val users = mockk<UserDao> {
        coEvery { this@mockk.get("mallory") } returns UserEntity(id = "mallory", displayName = "Mallory", createdAt = now, updatedAt = now)
        coEvery { setBlocked(any(), any(), any()) } returns 1
    }
    private val chats = mockk<ChatDao> {
        coEvery { get(chat) } returns ChatEntity(chat, ChatType.DIRECT, peerUserId = "mallory", createdAt = now, updatedAt = now)
    }
    private val messages = mockk<MessageDao>()

    private fun message(body: String?, sender: String = "mallory", type: MessageType = MessageType.TEXT, revoked: Boolean = false) =
        MessageEntity(
            id = ids.next(),
            chatId = chat,
            senderUserId = sender,
            isOutgoing = sender == "me",
            type = type,
            body = body,
            status = MessageStatus.RECEIVED,
            timestamp = now,
            isRevoked = revoked,
        )

    private fun viewModel(vararg newestFirst: MessageEntity, chatId: Ulid? = chat): ReportViewModel {
        every { messages.observeLatest(chat, any()) } returns
            flowOf(newestFirst.map { mockk { every { message } returns it } })
        val args = SavedStateHandle(mapOf("userId" to "mallory", "chatId" to chatId?.toString()))
        return ReportViewModel(args, client, users, chats, mockk<GroupDao>(), messages, ids) { id, blocked ->
            users.setBlocked(id, blocked, Instant.ofEpochMilli(clock.nowMillis())) > 0
        }
    }

    @Test
    fun `only the reported person's last five messages go along, oldest first`() = runTest {
        val vm = viewModel(
            message("mine", sender = "me"),
            message("six"),
            message(null, type = MessageType.IMAGE),
            message(null, revoked = true),
            message("four"),
            message("three"),
            message("two"),
            message("one"),
        )
        assertEquals(listOf("two", "three", "four", null, "six"), vm.state.value.messages.map { it.text })
        vm.onReason(ReportReason.Scam)
        vm.onNote("  please look ")
        vm.send()
        val report = reports.single()
        assertEquals(listOf("text", "text", "text", "image", "text"), report.messages?.map { it.kind })
        assertEquals(ReportContext.Direct, report.context)
        assertEquals("please look", report.note)
        assertTrue(vm.state.value.sent)
    }

    @Test
    fun `messages left out are not sent and blocking is a choice`() = runTest {
        val vm = viewModel(message("private"))
        vm.send()
        assertTrue(reports.isEmpty(), "a reason is required")
        vm.onReason(ReportReason.Other)
        vm.onIncludeMessages(false)
        vm.onBlock(false)
        vm.send()
        assertNull(reports.single().messages)
        assertNull(reports.single().note)
        coVerify(exactly = 0) { users.setBlocked(any(), any(), any()) }
    }

    @Test
    fun `the person is blocked even while offline and a retry reuses the report id`() = runTest {
        coEvery { client.send(capture(reports)) } throws IOException("offline") andThenThrows
            ApiException(429, "rate_limited", null) andThen Unit
        val vm = viewModel(chatId = null)
        vm.onReason(ReportReason.Spam)
        vm.send()
        assertEquals(ReportError.Unreachable, vm.state.value.error)
        assertFalse(vm.state.value.sent)
        coVerifyOrder {
            users.setBlocked("mallory", true, any())
            client.send(any())
        }
        vm.send()
        assertEquals(ReportError.TooMany, vm.state.value.error)
        vm.send()
        assertTrue(vm.state.value.sent)
        assertEquals(1, reports.map { it.id }.distinct().size)
        assertEquals(ReportContext.Profile, reports.last().context)
    }
}
