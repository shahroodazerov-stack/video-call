package com.aether.feature.settings.report

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageType
import com.aether.core.network.http.ApiException
import com.aether.core.network.report.ReportClient
import com.aether.core.network.report.ReportContext
import com.aether.core.network.report.ReportReason
import com.aether.core.network.report.ReportedMessage
import com.aether.core.network.report.UserReport
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ReportError { TooMany, Unreachable, Refused }

/** A message that would go with the report; [text] is null for media, of which only the kind is sent. */
@Immutable
data class ReportMessageUi(val id: String, val text: String?)

@Immutable
data class ReportUiState(
    val name: String = "",
    val reason: ReportReason? = null,
    val note: String = "",
    val messages: ImmutableList<ReportMessageUi> = persistentListOf(),
    val includeMessages: Boolean = true,
    val alreadyBlocked: Boolean = false,
    val block: Boolean = true,
    val sending: Boolean = false,
    val sent: Boolean = false,
    val error: ReportError? = null,
) {
    val canSend: Boolean get() = reason != null && !sending
}

/**
 * Reports a person to the service's moderators. Chats are end-to-end encrypted, so the moderators see nothing but what
 * this screen lists and the reporter agrees to send. Blocking happens on this phone and does not wait for the server.
 */
@HiltViewModel
class ReportViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val client: ReportClient,
    private val users: UserDao,
    private val chats: ChatDao,
    private val groups: GroupDao,
    private val messages: MessageDao,
    ids: UlidGenerator,
    private val clock: Clock,
) : ViewModel() {
    private val userId: String = requireNotNull(savedState["userId"])
    private val chatId = savedState.get<String>("chatId")?.let(Ulid::parseOrNull)
    private val messageId = savedState.get<String>("messageId")?.let(Ulid::parseOrNull)

    /** One id for every attempt: a retry after a lost answer is not a second report. */
    private val reportId = ids.next().toString()
    private var evidence = emptyList<ReportedMessage>()
    private val _state = MutableStateFlow(ReportUiState())
    val state: StateFlow<ReportUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val user = users.get(userId)
            evidence = findEvidence().map { it.toReported() }
            _state.update { state ->
                state.copy(
                    name = user?.displayName?.ifBlank { null } ?: user?.username?.let { "@$it" }.orEmpty(),
                    alreadyBlocked = user?.isBlocked == true,
                    messages = evidence.map { ReportMessageUi(it.id, it.text) }.toImmutableList(),
                )
            }
        }
    }

    fun onReason(reason: ReportReason) = _state.update { it.copy(reason = reason, error = null) }

    fun onNote(note: String) = _state.update { it.copy(note = note.take(UserReport.MAX_NOTE)) }

    fun onIncludeMessages(include: Boolean) = _state.update { it.copy(includeMessages = include) }

    fun onBlock(block: Boolean) = _state.update { it.copy(block = block) }

    fun send() {
        val current = _state.value
        val reason = current.reason ?: return
        if (!current.canSend) return
        _state.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            if (current.block) users.setBlocked(userId, true, Instant.ofEpochMilli(clock.nowMillis()))
            val error = try {
                val (context, groupId) = where()
                client.send(
                    UserReport(
                        id = reportId,
                        reportedUser = userId,
                        reason = reason,
                        context = context,
                        groupId = groupId,
                        note = current.note.trim().ifEmpty { null },
                        messages = evidence.takeIf { current.includeMessages && it.isNotEmpty() },
                    ),
                )
                null
            } catch (e: ApiException) {
                SafeLogger.w(TAG, e) { "report refused" }
                if (e.status == TOO_MANY_REQUESTS) ReportError.TooMany else ReportError.Refused
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "report not sent" }
                ReportError.Unreachable
            }
            _state.update { it.copy(sending = false, sent = error == null, error = error) }
        }
    }

    private suspend fun where(): Pair<ReportContext, String?> = when (chatId?.let { chats.get(it) }?.type) {
        ChatType.DIRECT -> ReportContext.Direct to null
        ChatType.GROUP -> ReportContext.Group to groups.getByChat(chatId)?.id?.toString()
        ChatType.CHANNEL, ChatType.COMMUNITY_ANNOUNCEMENTS -> ReportContext.Channel to null
        else -> ReportContext.Profile to null
    }

    /** The chosen message, or the last few this person sent in the chat. */
    private suspend fun findEvidence(): List<MessageEntity> {
        val found = when {
            messageId != null -> listOfNotNull(messages.get(messageId))
            chatId != null -> messages.observeLatest(chatId, RECENT).first().map { it.message }
            else -> emptyList()
        }
        return found.filter { it.senderUserId == userId && !it.isOutgoing && !it.isRevoked && it.type !in LOCAL_ONLY }
            .take(UserReport.MAX_MESSAGES)
            .reversed()
    }

    private fun MessageEntity.toReported() =
        ReportedMessage(id.toString(), timestamp.toEpochMilli(), type.reportKind(), body?.ifBlank { null }?.take(UserReport.MAX_TEXT))

    private companion object {
        const val TAG = "Report"
        const val RECENT = 100
        const val TOO_MANY_REQUESTS = 429
        val LOCAL_ONLY = setOf(MessageType.SYSTEM, MessageType.CALL_EVENT)
    }
}

/** The gateway's `kind` values. */
internal fun MessageType.reportKind(): String = when (this) {
    MessageType.TEXT -> "text"
    MessageType.IMAGE, MessageType.ALBUM -> "image"
    MessageType.VIDEO -> "video"
    MessageType.VOICE_NOTE -> "voice_note"
    MessageType.VIDEO_CIRCLE -> "video_circle"
    MessageType.DOCUMENT -> "file"
    MessageType.STICKER -> "sticker"
    MessageType.GIF -> "gif"
    MessageType.LOCATION, MessageType.LIVE_LOCATION -> "location"
    MessageType.CONTACT_CARD -> "contact"
    MessageType.POLL -> "poll"
    MessageType.STORY_REPLY -> "story"
    else -> "other"
}
