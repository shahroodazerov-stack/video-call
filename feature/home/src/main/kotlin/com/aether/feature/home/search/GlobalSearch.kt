package com.aether.feature.home.search

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.MessageSearchDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.search.MessageSearchEngine
import com.aether.core.database.search.MessageSearchHit
import com.aether.core.database.search.MessageSearchQuery
import com.aether.core.database.search.SearchHighlight
import com.aether.core.database.search.SearchOrder
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.feature.home.data.ChatRowMapper
import com.aether.feature.home.model.ChatKind
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.withContext

/** Phase 088 — one query over people, groups/channels and encrypted message history. */
interface GlobalSearch {
    suspend fun search(request: SearchRequest): SearchResults

    /** Title of the chat a scoped search runs in (null for a hidden or unknown chat). */
    suspend fun scopeTitle(chatId: String): String?
}

/**
 * Offline global search. Messages come from the FTS5 index (FTS4 fallback) ranked by windowed BM25 with highlighted
 * snippets; chips narrow hits by type, links or unread state, and with no text a chip browses the newest matching
 * messages instead. Documents also match on file name, links on their preview's URL and title. Vault chats are
 * excluded from every leg, so global search never reveals a hidden chat.
 */
class RoomGlobalSearch @Inject constructor(
    private val engine: MessageSearchEngine,
    private val search: MessageSearchDao,
    private val chats: ChatDao,
    private val users: UserDao,
    private val dispatchers: AetherDispatchers,
) : GlobalSearch {
    override suspend fun search(request: SearchRequest): SearchResults = withContext(dispatchers.io) {
        val text = request.text.trim()
        val chatId = request.chatId?.let(Ulid::parseOrNull)
        if (text.isEmpty() && request.filter == null) return@withContext SearchResults()
        val hidden = chats.lockedIds().toSet()
        val hits = messageHits(text, request.filter, chatId).filterNot { it.chatId in hidden }.take(LIMIT)
        val directory = text.isNotEmpty() && request.filter == null && chatId == null
        SearchResults(
            people = if (directory) people(text) else emptyList(),
            chats = if (directory) groups(text) else emptyList(),
            messages = describe(hits),
        )
    }

    override suspend fun scopeTitle(chatId: String): String? = withContext(dispatchers.io) {
        val chat = Ulid.parseOrNull(chatId)?.let { chats.get(it) }?.takeUnless { it.isLocked } ?: return@withContext null
        titleOf(chat, users.getAll(listOfNotNull(chat.peerUserId)).associateBy { it.id })
    }

    private suspend fun messageHits(text: String, filter: SearchFilter?, chatId: Ulid?): List<MessageSearchHit> {
        if (text.isEmpty()) return browse(requireNotNull(filter), chatId)
        val fts = engine.search(MessageSearchQuery(text, chatId = chatId, order = SearchOrder.RELEVANCE, limit = FTS_LIMIT))
        val pattern = likePattern(text)
        return when (filter) {
            null -> fts
            SearchFilter.Unread -> search.unreadAmong(fts.map { it.messageId }).toSet().let { ids -> fts.filter { it.messageId in ids } }
            SearchFilter.Links -> {
                val withLinks = search.withLinksAmong(fts.map { it.messageId }).toSet()
                (search.searchLinks(pattern, chatId, LIMIT) + fts.filter { it.messageId in withLinks }).distinctBy { it.messageId }
            }
            SearchFilter.Documents ->
                (search.searchDocuments(pattern, chatId, LIMIT) + fts.filter { it.type in filter.types }).distinctBy { it.messageId }
            else -> fts.filter { it.type in filter.types }
        }
    }

    private suspend fun browse(filter: SearchFilter, chatId: Ulid?): List<MessageSearchHit> = when (filter) {
        SearchFilter.Links -> search.searchLinks(null, chatId, LIMIT)
        SearchFilter.Documents -> search.browse(filter.types.toList(), anyType = false, unreadOnly = false, chatId = chatId, limit = LIMIT)
        SearchFilter.Unread -> search.browse(emptyList(), anyType = true, unreadOnly = true, chatId = chatId, limit = LIMIT)
        else -> search.browse(filter.types.toList(), anyType = false, unreadOnly = false, chatId = chatId, limit = LIMIT)
    }

    private suspend fun people(text: String): List<PersonResultUi> {
        val query = NameMatcher(text.removePrefix("@"))
        val found = users.searchable().asSequence()
            .filter { !it.isSelf && (query.matches(it.displayName) || query.matches(it.username)) }
            .take(PEOPLE_LIMIT)
            .toList()
        return found.map { user ->
            PersonResultUi(
                userId = user.id,
                name = user.displayName.ifBlank { user.username?.let { "@$it" }.orEmpty() },
                username = user.username,
                avatar = avatarOf(user.id, user.displayName, user.avatarLocalPath),
                chatId = chats.findDirectChat(user.id)?.takeUnless { it.isLocked }?.id?.toString(),
            )
        }
    }

    private suspend fun groups(text: String): List<ChatResultUi> {
        val query = NameMatcher(text)
        return chats.searchableByTitle().asSequence()
            .filter { query.matches(it.title) }
            .take(PEOPLE_LIMIT)
            .map { chat ->
                val title = chat.title.orEmpty()
                ChatResultUi(chat.id.toString(), title, avatarOf(chat.id.toString(), title, null), kindOf(chat.type))
            }
            .toList()
    }

    private suspend fun describe(hits: List<MessageSearchHit>): List<MessageResultUi> {
        if (hits.isEmpty()) return emptyList()
        val chatRows = hits.map { it.chatId }.distinct().mapNotNull { chats.get(it) }.associateBy { it.id }
        val people = users.getAll((hits.mapNotNull { it.senderUserId } + chatRows.values.mapNotNull { it.peerUserId }).distinct())
            .associateBy { it.id }
        val mapper = ChatRowMapper(ZoneId.systemDefault(), Locale.getDefault())
        val now = Instant.now()
        return hits.map { hit ->
            val chat = chatRows[hit.chatId]
            val marked = SearchHighlight.parse(hit.snippet)
            MessageResultUi(
                id = hit.messageId.toString(),
                chatId = hit.chatId.toString(),
                chatTitle = chat?.let { titleOf(it, people) }.orEmpty(),
                sender = hit.senderUserId?.let { people[it] }?.takeUnless { it.isSelf }?.displayName?.takeIf { it.isNotBlank() },
                text = marked.text,
                matches = marked.matches.toImmutableList(),
                kind = ChatRowMapper.previewKind(hit.type),
                time = mapper.timeLabel(hit.timestamp, now),
            )
        }
    }

    private fun titleOf(chat: ChatEntity, people: Map<String, UserEntity>): String =
        chat.title?.takeIf { it.isNotBlank() } ?: chat.peerUserId?.let { people[it]?.displayName }.orEmpty()

    private fun avatarOf(id: String, name: String, path: String?) =
        AvatarUiModel(id = id, displayName = name.ifBlank { "?" }, imageUrl = path?.let { "file://$it" })

    private fun kindOf(type: ChatType) = when (type) {
        ChatType.CHANNEL -> ChatKind.Channel
        ChatType.DIRECT -> ChatKind.Direct
        ChatType.NOTE_TO_SELF -> ChatKind.NoteToSelf
        ChatType.BROADCAST -> ChatKind.Group
        else -> ChatKind.Group
    }

    companion object {
        const val LIMIT = 50
        private const val FTS_LIMIT = 200
        private const val PEOPLE_LIMIT = 8

        fun escapeLike(text: String): String = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

        fun likePattern(text: String): String = "%${escapeLike(text)}%"
    }
}
