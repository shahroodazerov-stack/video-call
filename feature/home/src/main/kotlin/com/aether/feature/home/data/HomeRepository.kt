package com.aether.feature.home.data

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.FolderDao
import com.aether.core.database.dao.StoryDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.ChatFolderEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.relation.ChatListItem
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.sync.chat.ChatActivity
import com.aether.core.sync.selfsync.AccountStateSync
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.FolderUi
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.StoryChipUi
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Everything the Home hub shows, straight from the encrypted database (plus ephemeral activity). */
data class HomeData(
    val rows: List<ChatRowUi>,
    val stories: List<StoryChipUi>,
    val archivedCount: Int,
    val totalUnread: Int,
    val self: AvatarUiModel? = null,
    val requestCount: Int = 0,
)

interface HomeRepository {
    /** Rows of [tab]; the Vault tab lists [vaultFolder]'s chats (empty while the vault is locked). */
    fun observeHome(tab: HomeTab = HomeTab.All, vaultFolder: String? = null): Flow<HomeData>

    /** Rows of the Archive (archived, non-vault chats), mapped exactly like Home rows. */
    fun observeArchived(): Flow<List<ChatRowUi>>

    /** Message requests (1:1 chats a non-contact started), mapped like Home rows. */
    fun observeRequests(): Flow<List<ChatRowUi>>

    /** The user's custom folder tabs, in their saved order. */
    fun observeFolders(): Flow<List<FolderUi>>

    /** Creates ([FolderUi.id] blank) or updates a custom folder. */
    suspend fun saveFolder(folder: FolderUi)

    suspend fun deleteFolder(id: String)

    /** The hidden folder that holds an unlocked vault profile's chats, created on first use. */
    suspend fun vaultFolderOf(profileId: String): String
}

/** Live, non-idle chat activity keyed by presence scope, then user id (backed by `PresenceRepository`). */
fun interface ChatActivitySource {
    fun observe(): Flow<Map<String, Map<String, ChatActivity>>>
}

/**
 * Offline-first: every value is a Room `Flow` (chat list with peer, last message, draft, group/channel; story
 * authors; badge counts) combined with live typing/recording from [ChatActivitySource]. A one-minute tick
 * re-evaluates time labels, mutes and story expiry. Mapping runs on the default dispatcher, never on Main.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomHomeRepository @Inject constructor(
    private val chats: ChatDao,
    private val stories: StoryDao,
    private val users: UserDao,
    private val activity: ChatActivitySource,
    private val folders: FolderDao,
    private val ids: UlidGenerator,
    private val accountState: AccountStateSync,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : HomeRepository {
    private fun source(tab: HomeTab, vaultFolder: String?, now: Instant): Flow<List<ChatListItem>> {
        val main = { chats.observeChatList(archived = false, includeLocked = false) }
        return when (tab) {
            HomeTab.All -> main()
            HomeTab.Unread -> main().map { list -> list.filter { it.chat.unreadCount > 0 || it.chat.isMarkedUnread } }
            HomeTab.Personal -> main().map { list -> list.filter { it.chat.type == ChatType.DIRECT } }
            HomeTab.Groups -> main().map { list ->
                list.filter { it.chat.type == ChatType.GROUP || it.chat.type == ChatType.COMMUNITY_ANNOUNCEMENTS }
            }
            HomeTab.Channels -> main().map { list -> list.filter { it.chat.type == ChatType.CHANNEL } }
            HomeTab.Vault -> vaultFolder?.let { chats.observeVaultOf(Ulid.parse(it)) } ?: flowOf(emptyList())
            is HomeTab.Folder -> Ulid.parseOrNull(tab.id)?.let { chats.observeFolder(it, now) } ?: flowOf(emptyList())
        }
    }

    override fun observeFolders(): Flow<List<FolderUi>> = folders.observeFolders().map { all ->
        all.filter { !it.isSystem && it.position >= 0 }
            .map { FolderUi(it.id.toString(), it.name, it.emoji, it.includeRules, it.excludeRules) }
    }.distinctUntilChanged()

    /** Custom folders follow the user to their other linked devices (Phase 166). */
    override suspend fun saveFolder(folder: FolderUi) = withContext(dispatchers.io) {
        val at = Instant.ofEpochMilli(clock.nowMillis())
        val existing = Ulid.parseOrNull(folder.id)?.let { folders.get(it) }
        val entity = existing?.copy(
            name = folder.name.trim(),
            emoji = folder.emoji?.takeIf { it.isNotBlank() },
            includeRules = folder.include,
            excludeRules = folder.exclude,
            updatedAt = at,
        ) ?: ChatFolderEntity(
            id = ids.next(),
            name = folder.name.trim(),
            emoji = folder.emoji?.takeIf { it.isNotBlank() },
            position = folders.maxPosition() + 1,
            includeRules = folder.include,
            excludeRules = folder.exclude,
            createdAt = at,
            updatedAt = at,
        )
        accountState.saveFolder(entity)
    }

    override suspend fun deleteFolder(id: String) {
        withContext(dispatchers.io) { Ulid.parseOrNull(id)?.let { accountState.deleteFolder(it) } }
    }

    override suspend fun vaultFolderOf(profileId: String): String = withContext(dispatchers.io) {
        val id = vaultFolderId(profileId)
        if (folders.get(id) == null) {
            val at = Instant.ofEpochMilli(clock.nowMillis())
            folders.upsert(
                ChatFolderEntity(id = id, name = "", position = HIDDEN_POSITION, isSystem = true, createdAt = at, updatedAt = at),
            )
        }
        id.toString()
    }

    override fun observeArchived(): Flow<List<ChatRowUi>> = minutes().flatMapLatest { now ->
        rowsOf(chats.observeChatList(archived = true, includeLocked = false), now)
    }.distinctUntilChanged().flowOn(dispatchers.default)

    override fun observeRequests(): Flow<List<ChatRowUi>> = minutes().flatMapLatest { now ->
        rowsOf(chats.observeRequests(), now)
    }.distinctUntilChanged().flowOn(dispatchers.default)

    private fun rowsOf(source: Flow<List<ChatListItem>>, now: Instant): Flow<List<ChatRowUi>> = combine(
        source,
        activity.observe(),
        users.observeSelf(),
    ) { items, live, self ->
        val mapper = ChatRowMapper(ZoneId.systemDefault(), Locale.getDefault())
        val perChat = items.mapNotNull { item ->
            ChatRowMapper.activityOf(item, live, self?.id)?.let { item.chat.id.toString() to it }
        }.toMap()
        val names = ChatRowMapper.nameIds(items, perChat).takeIf { it.isNotEmpty() }?.let { ids ->
            users.getAll(ids.toList()).associateBy { it.id }
        }.orEmpty()
        items.map { mapper.map(it, now, perChat[it.chat.id.toString()], names, self?.id) }
    }

    override fun observeHome(tab: HomeTab, vaultFolder: String?): Flow<HomeData> = minutes().flatMapLatest { now ->
        val rows = rowsOf(source(tab, vaultFolder, now), now)
        val storyChips = combine(stories.observeAuthors(now), users.observeSelf()) { authors, self ->
            val people = users.getAll(authors.map { it.authorUserId }).associateBy { it.id }
            authors.map { author ->
                val user = people[author.authorUserId]
                val isSelf = author.authorUserId == self?.id
                val name = user?.displayName?.takeIf { it.isNotBlank() } ?: user?.username?.let { "@$it" }.orEmpty()
                StoryChipUi(
                    authorId = author.authorUserId,
                    name = name,
                    avatar = AvatarUiModel(
                        id = author.authorUserId,
                        displayName = name.ifBlank { "?" },
                        imageUrl = user?.avatarLocalPath?.let { "file://$it" },
                        story = if (author.unseenCount > 0) StoryRingState.Unseen else StoryRingState.Seen,
                    ),
                    isSelf = isSelf,
                    unseen = author.unseenCount,
                )
            }
        }
        combine(
            rows,
            storyChips,
            combine(chats.observeArchivedCount(), chats.observeRequestCount(), ::Pair),
            chats.observeTotalUnread(now),
            users.observeSelf(),
        ) { r, s, (archived, requests), unread, self ->
            val me = self?.let {
                AvatarUiModel(
                    id = it.id,
                    displayName = it.displayName.ifBlank { "?" },
                    imageUrl = it.avatarLocalPath?.let { path -> "file://$path" },
                )
            }
            HomeData(r, s, archived, unread, me, requests)
        }
    }.distinctUntilChanged().flowOn(dispatchers.default)

    private fun minutes(): Flow<Instant> = flow {
        while (true) {
            emit(Instant.ofEpochMilli(clock.nowMillis()))
            delay(MINUTE_MS)
        }
    }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val HIDDEN_POSITION = -1
        private const val VAULT_FOLDER_DOMAIN = "Aether_Vault_Folder_v1:"

        /** Deterministic per profile, so every unlock of the same profile reaches the same hidden folder. */
        fun vaultFolderId(profileId: String): Ulid {
            val digest = MessageDigest.getInstance("SHA-256").digest((VAULT_FOLDER_DOMAIN + profileId).toByteArray(Charsets.UTF_8))
            return Ulid.fromBytes(digest.copyOf(Ulid.BYTES))
        }
    }
}
