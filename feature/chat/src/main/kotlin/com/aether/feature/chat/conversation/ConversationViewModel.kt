package com.aether.feature.chat.conversation

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.database.model.ChatType
import com.aether.core.database.relation.MessageWithRelations
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.sync.chat.ChatActivity
import com.aether.core.sync.chat.ChatPresence
import com.aether.core.sync.chat.ChatPrivacySettings
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.ChatSnapshot
import com.aether.core.sync.chat.EditResult
import com.aether.core.sync.chat.MentionCandidate
import com.aether.core.sync.chat.Mentions
import com.aether.core.sync.chat.MessageReminderRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.OutgoingLinkPreview
import com.aether.core.sync.chat.OutgoingMention
import com.aether.core.sync.chat.PresenceRepository
import com.aether.core.sync.chat.ReminderPreset
import com.aether.core.sync.chat.ReminderTimes
import com.aether.core.sync.chat.ResolvedChatPrivacy
import com.aether.core.sync.chat.SafetyNumberRepository
import com.aether.core.sync.chat.SendOptions
import com.aether.core.sync.push.VisibleChat
import com.aether.feature.chat.R
import com.aether.feature.chat.data.LinkPreviewLoader
import com.aether.feature.chat.data.NetworkStatus
import com.aether.feature.chat.data.QuickReactionStore
import com.aether.feature.chat.data.firstUrl
import com.aether.feature.chat.emoji.EmojiCatalog
import com.aether.feature.chat.emoji.EmojiRepository
import com.aether.feature.chat.emoji.QuickReactions
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiMapper
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.ReplyPreviewUi
import com.aether.feature.chat.model.TimelineItem
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/**
 * Conversation screen state (Phases 089–109). The timeline is a reverse Room `PagingSource`; every user action is a
 * repository write (DB + outbox) and the UI re-renders from Room — nothing is mutated optimistically in memory.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
@Suppress("TooManyFunctions")
class ConversationViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val chats: ChatRepository,
    private val messages: MessageRepository,
    private val presence: PresenceRepository,
    private val reminders: MessageReminderRepository,
    private val privacy: ResolvedChatPrivacy,
    private val quickReactions: QuickReactionStore,
    private val emoji: EmojiRepository,
    network: NetworkStatus,
    private val clock: Clock,
    private val safety: SafetyNumberRepository,
    private val dispatchers: AetherDispatchers,
    private val linkPreviews: LinkPreviewLoader,
    private val visibleChat: VisibleChat = VisibleChat(),
) : ViewModel(), ConversationCommands {
    val chatId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ARG_CHAT_ID)) { "chatId argument missing" })
    private val focusMessageId: String? = savedStateHandle.get<String>(ARG_FOCUS)
    private val zone: ZoneId = ZoneId.systemDefault()

    private val composerText = MutableStateFlow("")
    private val replyTo = MutableStateFlow<ReplyPreviewUi?>(null)
    private val editing = MutableStateFlow<EditingUi?>(null)
    private val selection = MutableStateFlow<ImmutableSet<String>>(persistentSetOf())
    private val highlight = MutableStateFlow<String?>(null)
    private val anchor = MutableStateFlow<Int?>(null)
    private val viewOnce = MutableStateFlow<MessageUiModel?>(null)
    private val selfId = MutableStateFlow("")
    private val emojiCatalog = MutableStateFlow<EmojiCatalog?>(null)
    private val effects = Channel<ConversationEffect>(Channel.BUFFERED)
    private var typingJob: Job? = null
    private var draftBeforeEdit: Pair<String, ReplyPreviewUi?>? = null
    private var highlightJob: Job? = null

    val effect: Flow<ConversationEffect> = effects.receiveAsFlow()

    /** The full emoji set, loaded on first use of the picker. */
    val emojiCatalogState: StateFlow<EmojiCatalog?> = emojiCatalog.asStateFlow()

    private val snapshot: StateFlow<ChatSnapshot?> = chats.observeChat(chatId).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private data class UnreadBoundary(val after: Instant?, val count: Int)

    /** Read marker captured when the screen opened: the unread divider sits above the first message after it. */
    private val openedUnread = CompletableDeferred<UnreadBoundary?>()

    private val presenceFlow: Flow<ChatPresence> = snapshot.filterNotNull().map { it.presenceScope() }.distinctUntilChanged()
        .flatMapLatest { (scope, peer) -> presence.observe(scope, peer) }

    /** Bumped when the user accepts a new safety number, so the header re-reads the identity state. */
    private val identityAccepted = MutableStateFlow(0)

    private val header: Flow<ConversationHeaderUi?> =
        combine(snapshot, presenceFlow, privacy.settings, identityAccepted) { snap, live, sharing, _ ->
            snap?.let { headerOf(it, live, sharing) }
        }

    private val dismissedLink = MutableStateFlow<String?>(null)

    /** The card for the first link typed, fetched once the URL stops changing. */
    private val linkPreview: StateFlow<OutgoingLinkPreview?> = combine(composerText, editing) { text, edit ->
        if (edit == null) firstUrl(text) else null
    }.distinctUntilChanged()
        .debounce { url -> if (url == null) 0L else LINK_DEBOUNCE_MILLIS }
        .combine(dismissedLink) { url, dismissed -> url.takeIf { it != dismissed } }
        .distinctUntilChanged()
        .mapLatest { url -> url?.let { linkPreviews.load(it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val pickedMentions = mutableListOf<MentionCandidate>()
    private val mentionsInserted = MutableStateFlow(0)

    /** Suggestions for an `@query` at the end of the text, in groups only. */
    private val mentionSuggestions: Flow<ImmutableList<MentionUi>> =
        snapshot.map { snap -> snap?.takeIf { it.chat.type == ChatType.GROUP }?.canModerate }
            .distinctUntilChanged()
            .flatMapLatest { canModerate ->
                if (canModerate == null) {
                    flowOf(persistentListOf())
                } else {
                    combine(composerText, chats.observeMentionCandidates(chatId), selfId) { text, members, self ->
                        // ponytail: looks only at the end of the text; track the cursor to mention inside a sentence.
                        val query = Mentions.queryAt(text, text.length)
                        query?.let { Mentions.suggestions(it, members, self, canModerate) }.orEmpty()
                            .map { MentionUi(it.userId, it.displayName) }
                            .toImmutableList()
                    }
                }
            }

    private val composerBase = combine(
        composerText,
        replyTo,
        editing,
        messages.observeScheduled(chatId),
        linkPreview,
    ) { text, reply, edit, scheduled, link ->
        ComposerUi(text, reply, edit, scheduled.size, link?.let { ComposerLinkUi(it.url, it.title ?: it.url) })
    }

    private val composer = combine(composerBase, mentionSuggestions, mentionsInserted) { base, suggestions, inserted ->
        base.copy(mentions = suggestions, mentionsInserted = inserted)
    }

    private val pinned = chats.observePinned(chatId).map { list ->
        list.map { pin ->
            PinnedUi(pin.message.id.toString(), pin.message.body.orEmpty(), MessageUiMapper.kindOf(pin.message.type, null))
        }.toImmutableList()
    }

    private val threadParticipants = messages.observeThreadParticipants(chatId).map { byRoot ->
        byRoot.entries.associate { (root, users) -> root.toString() to users.take(MAX_THREAD_AVATARS).toImmutableList() }.toImmutableMap()
    }

    private data class Reactions(val quick: String, val bar: ImmutableList<String>, val recents: ImmutableList<String>)

    private val reactionState = combine(quickReactions.quickReaction, quickReactions.recents) { quick, recents ->
        Reactions(quick, QuickReactions.bar(quick, recents), recents.toImmutableList())
    }

    val uiState: StateFlow<ConversationUiState> = combine(
        combine(header, pinned, composer, ::Triple),
        combine(selection, viewOnce, threadParticipants, ::Triple),
        reactionState,
        combine(network.profile(), highlight, selfId, ::Triple),
        snapshot,
    ) { (h, p, c), (selected, secret, threads), reactions, (profile, highlighted, self), snap ->
        ConversationUiState(
            header = h,
            pinned = p,
            composer = c,
            selection = selected,
            quickReaction = reactions.quick,
            quickBar = reactions.bar,
            recentEmoji = reactions.recents,
            isOffline = profile == NetworkProfile.OFFLINE,
            unreadCount = snap?.chat?.unreadCount ?: 0,
            highlightedMessageId = highlighted,
            selfUserId = self,
            threadParticipants = threads,
            viewOnce = secret,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ConversationUiState())

    /**
     * Reverse timeline with day and unread dividers (Phase 090). A large unread backlog opens anchored at the first
     * unread message; jumping to an unloaded message re-anchors the pager around it. The page cache collects the
     * pages, and so runs the row mapping (Markdown parsing included) and the dividers, on the default dispatcher:
     * `cachedIn(viewModelScope)` would run them on the main thread for every page loaded while scrolling.
     */
    val timeline: Flow<PagingData<TimelineItem>> = flow {
        val self = chats.selfUserId()
        val boundary = openedUnread.await()
        val mapper = MessageUiMapper(self) { Instant.ofEpochMilli(clock.nowMillis()) }
        emitAll(
            anchor.flatMapLatest { position -> messages.timeline(chatId, position) }.map { paging ->
                paging.map { TimelineItem.Message(withNoticeNames(mapper.map(it))) }.withDividers(boundary)
            },
        )
    }.cachedIn(viewModelScope + dispatchers.default)

    /** Fills in the display names of the members a group notice names (runs in the paging transform, off main). */
    private suspend fun withNoticeNames(message: MessageUiModel): MessageUiModel {
        val notice = message.groupNotice?.takeIf { it.targets.isNotEmpty() } ?: return message
        val named = notice.targets.map { target ->
            if (target.isSelf) target else target.copy(name = chats.observeUser(target.userId).first()?.displayName ?: target.name)
        }
        return message.copy(groupNotice = notice.copy(targets = named.toImmutableList()))
    }

    /** Pager anchor: `null` = live edge, otherwise the row position the pager loads around. */
    internal val anchorPosition: StateFlow<Int?> = anchor.asStateFlow()

    init {
        viewModelScope.launch {
            selfId.value = chats.selfUserId()
            val opened = snapshot.filterNotNull().first().chat
            val boundary = UnreadBoundary(opened.lastReadAt, opened.unreadCount).takeIf { it.count > 0 }
            if (boundary != null && boundary.count > UNREAD_ANCHOR_THRESHOLD && focusMessageId == null) {
                anchor.value = boundary.count - 1
            }
            openedUnread.complete(boundary)
        }
        viewModelScope.launch {
            chats.observeDraft(chatId).first()?.let { draft ->
                composerText.value = draft.text
                draft.replyToMessageId?.let { id -> messages.observeMessage(id).first()?.let { replyTo.value = it.toReplyPreview() } }
            }
            combine(composerText, replyTo) { text, reply -> text to reply }
                .drop(1)
                .debounce(DRAFT_DEBOUNCE_MILLIS)
                .collect { (text, reply) ->
                    if (editing.value == null) chats.saveDraft(chatId, text, reply?.messageId?.let(Ulid::parseOrNull))
                }
        }
        focusMessageId?.let { id -> loadAround(id) }
    }

    private fun PagingData<TimelineItem.Message>.withDividers(boundary: UnreadBoundary?): PagingData<TimelineItem> =
        insertSeparators { newer: TimelineItem.Message?, older: TimelineItem.Message? ->
            if (newer == null) return@insertSeparators null
            val newerMessage = newer.message
            val readUpTo = boundary?.after?.toEpochMilli() ?: Long.MIN_VALUE
            val unreadEdge = boundary != null && !newerMessage.isOutgoing &&
                newerMessage.timestampMillis > readUpTo &&
                (older == null || older.message.timestampMillis <= readUpTo)
            val newerDay = epochDay(newerMessage.timestampMillis)
            when {
                unreadEdge -> TimelineItem.UnreadDivider(boundary?.count ?: 0)
                older == null || epochDay(older.message.timestampMillis) != newerDay -> TimelineItem.DayDivider(newerDay)
                else -> null
            }
        }

    private fun epochDay(millis: Long): Long = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    private fun ChatSnapshot.presenceScope(): Pair<String, String?> =
        peer?.let { it.id to it.id } ?: group?.let { it.id.toString() to null } ?: (chat.id.toString() to null)

    private suspend fun headerOf(snap: ChatSnapshot, live: ChatPresence, sharing: ChatPrivacySettings): ConversationHeaderUi {
        val type = snap.chat.type
        val isGroup = type == ChatType.GROUP || type == ChatType.COMMUNITY_ANNOUNCEMENTS || type == ChatType.CHANNEL
        val title = snap.peer?.displayName ?: snap.group?.name ?: snap.chat.title.orEmpty()
        val names = live.activities.mapKeys { (userId, _) ->
            if (isGroup) chats.observeUser(userId).first()?.displayName ?: userId else ""
        }
        return ConversationHeaderUi(
            chatId = snap.chat.id.toString(),
            title = title,
            avatarId = snap.peer?.id ?: snap.chat.id.toString(),
            peerUserId = snap.peer?.id,
            groupId = snap.group?.id?.toString(),
            isGroup = isGroup,
            memberCount = snap.memberCount,
            // Reciprocity (Phase 095): hiding your own presence also hides everybody else's.
            online = live.online && sharing.shareOnlineStatus,
            lastSeenMillis = live.lastSeenAt?.toEpochMilli()?.takeIf { sharing.shareLastSeen },
            activities = names.toImmutableMap(),
            isVerified = snap.peer?.identityVerified == true,
            canCall = type == ChatType.DIRECT || type == ChatType.GROUP,
            disappearingSeconds = snap.chat.disappearingTimerSeconds,
            isNoteToSelf = type == ChatType.NOTE_TO_SELF,
            keyChangePending = type == ChatType.DIRECT && snap.peer?.id?.let { safety.needsApproval(it) } == true,
            isBlocked = type == ChatType.DIRECT && snap.peer?.isBlocked == true,
            isRequest = snap.chat.isRequest,
            isBroadcast = type == ChatType.BROADCAST,
            canModerate = snap.canModerate,
            isChannel = type == ChatType.CHANNEL,
            readOnly = snap.readOnly,
        )
    }

    // region Navigation

    override fun openInfo() {
        val header = uiState.value.header ?: return
        val destination = when {
            header.peerUserId != null -> AetherDestination.ContactInfo(header.peerUserId)
            header.isChannel -> AetherDestination.Channel(header.chatId)
            header.groupId != null -> AetherDestination.GroupInfo(header.groupId)
            header.isBroadcast -> AetherDestination.BroadcastList(header.chatId)
            else -> return
        }
        effects.trySend(ConversationEffect.Navigate(destination))
    }

    override fun openSafetyNumber() {
        val peer = uiState.value.header?.peerUserId ?: return
        effects.trySend(ConversationEffect.Navigate(AetherDestination.SafetyNumber(peer)))
    }

    override fun acceptNewSafetyNumber() {
        val peer = uiState.value.header?.peerUserId ?: return
        viewModelScope.launch {
            safety.approveNewIdentity(peer)
            identityAccepted.value++
        }
    }

    /** The screen is resumed ([visible]) or paused: notifications for this chat are skipped while it is on screen. */
    fun onVisible(visible: Boolean) {
        if (visible) visibleChat.shown(chatId) else visibleChat.hidden(chatId)
    }

    override fun onCleared() {
        visibleChat.hidden(chatId)
        super.onCleared()
    }

    override fun unblockPeer() {
        val peer = uiState.value.header?.peerUserId ?: return
        viewModelScope.launch { chats.setBlocked(peer, blocked = false) }
    }

    override fun acceptRequest() {
        viewModelScope.launch { chats.acceptRequest(chatId) }
    }

    override fun declineRequest(block: Boolean) {
        val peer = uiState.value.header?.peerUserId
        viewModelScope.launch {
            if (block && peer != null) chats.setBlocked(peer, blocked = true)
            chats.deleteRequest(chatId)
            effects.trySend(ConversationEffect.Close)
        }
    }

    override fun startCall(video: Boolean) {
        effects.trySend(ConversationEffect.Navigate(AetherDestination.StartCall(chatId.toString(), video)))
    }

    override fun openScheduled() {
        effects.trySend(ConversationEffect.Navigate(AetherDestination.ScheduledMessages(chatId.toString())))
    }

    override fun openThread(message: MessageUiModel) {
        effects.trySend(ConversationEffect.Navigate(AetherDestination.Thread(chatId.toString(), message.id)))
    }

    override fun openMedia(message: MessageUiModel, index: Int) {
        effects.trySend(ConversationEffect.Navigate(AetherDestination.MediaViewer(chatId.toString(), message.id, index)))
    }

    // endregion
    // region Composer

    private var selectedCheckIn: String? = null

    override fun draftCheckIn(text: String) {
        if (composerText.value.isNotEmpty() || editing.value != null) return
        onTextChange(text)
        selectedCheckIn = text
    }

    override fun onTextChange(text: String) {
        selectedCheckIn = null
        composerText.value = text
        if (editing.value != null) return
        typingJob?.cancel()
        typingJob = viewModelScope.launch {
            val scope = snapshot.value?.presenceScope()?.first ?: return@launch
            if (text.isNotBlank()) {
                presence.setOwnActivity(scope, ChatActivity.TYPING)
                delay(TYPING_IDLE_MILLIS)
            }
            presence.setOwnActivity(scope, ChatActivity.IDLE)
        }
    }

    /**
     * One-shot: the Quick Voice Note widget (Phase 178) opened this chat to record. Consumed so a configuration change
     * or returning to the chat later does not open the recorder again.
     */
    fun consumeVoiceNoteRequest(): Boolean {
        val requested = savedStateHandle.get<Boolean>(ARG_START_VOICE_NOTE) == true
        if (requested) savedStateHandle[ARG_START_VOICE_NOTE] = false
        return requested
    }

    /** Voice/video-circle recording indicator (Phase 095). */
    override fun onRecording(active: Boolean, video: Boolean) {
        viewModelScope.launch {
            val scope = snapshot.value?.presenceScope()?.first ?: return@launch
            val activity = when {
                !active -> ChatActivity.IDLE
                video -> ChatActivity.RECORDING_VIDEO
                else -> ChatActivity.RECORDING_VOICE
            }
            presence.setOwnActivity(scope, activity)
        }
    }

    override fun startReply(message: MessageUiModel) {
        if (message.isRevoked) return
        if (editing.value != null) leaveEdit()
        replyTo.value = ReplyPreviewUi(
            messageId = message.id,
            authorId = message.senderId,
            isOwn = message.isOutgoing,
            snippet = message.copyableText.orEmpty().take(SNIPPET),
            kind = message.kind,
        )
    }

    override fun pickMention(mention: MentionUi) {
        val text = composerText.value
        val query = Mentions.queryAt(text, text.length) ?: return
        val candidate = MentionCandidate(mention.userId, mention.name, null)
        pickedMentions += candidate
        onTextChange(Mentions.insert(text, query, text.length, candidate).text)
        mentionsInserted.value++
    }

    /** Where the picked names still stand in [text]; longest first so that "@Ann Lee" wins over "@Ann". */
    private fun mentionsIn(text: String): List<OutgoingMention> =
        pickedMentions.sortedByDescending { it.displayName.length }.flatMap { candidate ->
            val label = "@" + candidate.displayName
            Regex(Regex.escape(label)).findAll(text).map { OutgoingMention(it.range.first, label.length, candidate.userId) }.toList()
        }

    override fun dismissLinkPreview() {
        dismissedLink.value = linkPreview.value?.url
    }

    /** Opens the 1:1 chat with the author, their words quoted in its composer (before anything already drafted there). */
    override fun replyPrivately(message: MessageUiModel) {
        val author = message.senderId ?: return
        val quote = message.copyableText.orEmpty().take(SNIPPET).lines().joinToString("") { "> $it\n" }
        viewModelScope.launch {
            val direct = chats.openDirectChat(author)
            val draft = chats.observeDraft(direct).first()
            val replyId = draft?.replyToMessageId
            chats.saveDraft(direct, quote + draft?.text.orEmpty(), replyId)
            effects.send(ConversationEffect.Navigate(AetherDestination.Chat(direct.toString())))
        }
    }

    override fun cancelReply() {
        replyTo.value = null
    }

    override fun startEdit(message: MessageUiModel) {
        if (!message.canEdit) {
            effects.trySend(ConversationEffect.ShowMessage(R.string.chat_edit_window_expired))
            return
        }
        if (editing.value == null) draftBeforeEdit = composerText.value to replyTo.value
        replyTo.value = null
        editing.value = EditingUi(message.id, message.body.orEmpty())
        composerText.value = message.body.orEmpty()
    }

    override fun cancelEdit() = leaveEdit()

    /** Puts back what was being written before [startEdit] took over the composer. */
    private fun leaveEdit() {
        val (text, reply) = draftBeforeEdit ?: ("" to null)
        draftBeforeEdit = null
        editing.value = null
        composerText.value = text
        replyTo.value = reply
    }

    /** Send (or save the edit) of the composer text; [scheduleAt]/[silent]/[viewOnce] come from the long-press Send menu. */
    override fun send(silent: Boolean, scheduleAt: Instant?, viewOnce: Boolean) {
        val text = composerText.value
        val header = uiState.value.header
        if (text.isBlank() || header?.isBlocked == true || header?.isRequest == true) return
        val edit = editing.value
        if (edit != null) {
            saveEdit(edit, text)
            return
        }
        val reply = replyTo.value
        val preview = linkPreview.value?.takeIf { it.url == firstUrl(text) }
        composerText.value = ""
        replyTo.value = null
        dismissedLink.value = null
        val mentions = mentionsIn(text)
        val urgent = selectedCheckIn == text && reply == null && !silent && scheduleAt == null && !viewOnce && mentions.isEmpty()
        selectedCheckIn = null
        pickedMentions.clear()
        viewModelScope.launch {
            if (urgent) {
                messages.checkIn(chatId, text)
            } else {
                messages.send(chatId, OutgoingContent.Text(text, mentions, preview), options(reply, silent, scheduleAt, viewOnce))
            }
            chats.saveDraft(chatId, "", null)
            effects.send(
                if (scheduleAt != null) ConversationEffect.ShowMessage(R.string.chat_scheduled_toast) else ConversationEffect.MessageSent,
            )
        }
    }

    private fun saveEdit(edit: EditingUi, text: String) {
        viewModelScope.launch {
            val result = messages.edit(chatId, Ulid.parse(edit.messageId), text)
            if (result != EditResult.APPLIED && result != EditResult.UNCHANGED) {
                val error = if (result == EditResult.WINDOW_EXPIRED) R.string.chat_edit_window_expired else R.string.chat_edit_failed
                effects.send(ConversationEffect.ShowMessage(error))
            }
            leaveEdit()
        }
    }

    /** Poll / checklist from the attachment sheet. */
    override fun sendContent(content: OutgoingContent, silent: Boolean, scheduleAt: Instant?) {
        val reply = replyTo.value
        replyTo.value = null
        viewModelScope.launch {
            messages.send(chatId, content, options(reply, silent, scheduleAt, false))
            effects.send(ConversationEffect.MessageSent)
        }
    }

    /** Hands the pending reply to a media send (voice note) and clears the reply bar. */
    fun takeReplyForSend(): String? = replyTo.value?.messageId.also { replyTo.value = null }

    private fun options(reply: ReplyPreviewUi?, silent: Boolean, scheduleAt: Instant?, viewOnce: Boolean) = SendOptions(
        replyToMessageId = reply?.messageId?.let(Ulid::parseOrNull),
        silent = silent,
        scheduleAt = scheduleAt,
        viewOnce = viewOnce,
    )

    // endregion
    // region Reactions (Phase 094)

    /** Adds [emoji] as the user's reaction, or removes it when it already is their reaction. */
    override fun toggleReaction(message: MessageUiModel, emoji: String) {
        if (message.isRevoked) return
        val own = message.reactions.any { it.emoji == emoji && it.includesSelf }
        viewModelScope.launch {
            messages.react(chatId, Ulid.parse(message.id), emoji, remove = own)
            if (!own) quickReactions.recordUse(emoji)
        }
    }

    override fun quickReact(message: MessageUiModel) {
        toggleReaction(message, uiState.value.quickReaction.ifEmpty { QuickReactionStore.DEFAULT })
    }

    override fun setQuickReaction(emoji: String) {
        viewModelScope.launch {
            quickReactions.setQuickReaction(emoji)
            effects.send(ConversationEffect.ShowMessage(R.string.chat_emoji_quick_set))
        }
    }

    /** Emoji typed from the composer drawer. */
    override fun insertEmoji(glyph: String) {
        onTextChange(composerText.value + glyph)
        viewModelScope.launch { quickReactions.recordUse(glyph) }
    }

    override fun loadEmojiCatalog() {
        if (emojiCatalog.value != null) return
        viewModelScope.launch { emojiCatalog.value = emoji.catalog() }
    }

    /** Everyone who reacted to [messageId], with display names, oldest first. */
    override fun reactorsOf(messageId: String): Flow<ImmutableList<ReactorUi>> =
        messages.observeReactions(Ulid.parse(messageId)).map { list ->
            val self = selfId.value
            list.sortedBy { it.reactedAt }.map { reaction ->
                val isSelf = reaction.reactorUserId == self
                val name = if (isSelf) null else chats.observeUser(reaction.reactorUserId).first()?.displayName
                ReactorUi(reaction.reactorUserId, name ?: reaction.reactorUserId, reaction.emoji, isSelf)
            }.toImmutableList()
        }

    /** Who has [messageId] so far: readers first, then those it only reached. */
    override fun receiptsOf(messageId: String): Flow<ImmutableList<ReceiptUi>> =
        messages.observeReceipts(Ulid.parse(messageId)).map { list ->
            list.mapNotNull { receipt ->
                val at = receipt.readAt ?: receipt.deliveredAt ?: return@mapNotNull null
                val name = chats.observeUser(receipt.userId).first()?.displayName ?: receipt.userId
                ReceiptUi(receipt.userId, name, receipt.readAt != null, at.toEpochMilli())
            }.toImmutableList()
        }

    // endregion
    // region Message actions

    override fun setStarred(ids: Collection<String>, starred: Boolean) {
        viewModelScope.launch { messages.setStarred(ids.map(Ulid::parse), starred) }
    }

    override fun pin(message: MessageUiModel, pinned: Boolean) {
        viewModelScope.launch {
            val id = Ulid.parse(message.id)
            if (pinned) {
                if (messages.pin(chatId, id).isNotEmpty()) effects.send(ConversationEffect.ShowMessage(R.string.chat_pin_evicted))
            } else {
                messages.unpin(chatId, id)
            }
        }
    }

    override fun unpin(messageId: String) {
        viewModelScope.launch { messages.unpin(chatId, Ulid.parse(messageId)) }
    }

    override fun revoke(ids: Collection<String>) {
        viewModelScope.launch {
            ids.forEach { messages.revoke(chatId, Ulid.parse(it)) }
            clearSelection()
        }
    }

    override fun deleteForMe(ids: Collection<String>) {
        viewModelScope.launch {
            messages.deleteForMe(ids.map(Ulid::parse))
            clearSelection()
        }
    }

    override fun retry(message: MessageUiModel) {
        viewModelScope.launch { messages.retry(Ulid.parse(message.id)) }
    }

    override fun remind(message: MessageUiModel, preset: ReminderPreset) = remindAt(message, ReminderTimes.resolve(preset, now(), zone))

    override fun remindAt(message: MessageUiModel, at: Instant) {
        viewModelScope.launch {
            reminders.remind(Ulid.parse(message.id), at)
            effects.send(ConversationEffect.ShowMessage(R.string.chat_reminder_set))
        }
    }

    override fun vote(message: MessageUiModel, options: Set<Int>) {
        val poll = message.poll ?: return
        viewModelScope.launch {
            if (!messages.vote(chatId, Ulid.parse(poll.pollId), options)) {
                effects.send(ConversationEffect.ShowMessage(R.string.chat_poll_vote_rejected))
            }
        }
    }

    override fun closePoll(message: MessageUiModel) {
        val poll = message.poll ?: return
        viewModelScope.launch { messages.closePoll(Ulid.parse(poll.pollId)) }
    }

    /** Voters of a non-anonymous poll for the breakdown sheet (Phase 107). */
    override fun votersOf(messageId: String): Flow<ImmutableList<VoterUi>> = messages.observeMessage(Ulid.parse(messageId)).map { row ->
        val poll = row?.poll?.takeIf { !it.poll.isAnonymous } ?: return@map persistentListOf()
        val self = selfId.value
        poll.votes.sortedWith(compareBy({ it.optionIndex }, { it.votedAt })).map { vote ->
            val name = if (vote.voterUserId == self) null else chats.observeUser(vote.voterUserId).first()?.displayName
            VoterUi(vote.voterUserId, name ?: vote.voterUserId, vote.optionIndex)
        }.toImmutableList()
    }

    override fun addChecklistItem(message: MessageUiModel, text: String) {
        if (text.isBlank()) return
        viewModelScope.launch { messages.addChecklistItem(chatId, Ulid.parse(message.id), text.trim()) }
    }

    override fun toggleChecklistItem(message: MessageUiModel, itemId: String, checked: Boolean) {
        viewModelScope.launch { messages.setChecklistItemChecked(chatId, Ulid.parse(message.id), Ulid.parse(itemId), checked) }
    }

    override fun removeChecklistItem(message: MessageUiModel, itemId: String) {
        viewModelScope.launch { messages.removeChecklistItem(chatId, Ulid.parse(message.id), Ulid.parse(itemId)) }
    }

    /** Opens the FLAG_SECURE viewer (Phase 103); the content is wiped when it closes. */
    override fun openViewOnce(message: MessageUiModel) {
        if (!message.isViewOnce || message.viewOnceConsumed || message.isOutgoing) return
        viewOnce.value = message
    }

    override fun closeViewOnce() {
        val open = viewOnce.value ?: return
        viewOnce.value = null
        viewModelScope.launch { messages.consumeViewOnce(Ulid.parse(open.id)) }
    }

    /** Superseded versions of an edited message, newest first (Phase 101). */
    override fun editHistory(messageId: String): Flow<ImmutableList<EditVersionUi>> =
        messages.observeEditHistory(Ulid.parse(messageId)).map { edits ->
            edits.sortedByDescending { it.version }.map { EditVersionUi(it.version, it.previousBody.orEmpty(), it.editedAt.toEpochMilli()) }
                .toImmutableList()
        }

    // endregion
    // region Selection (Phase 096)

    override fun toggleSelection(id: String) {
        selection.update { current -> if (id in current) current.toPersistentSet().remove(id) else current.toPersistentSet().add(id) }
    }

    override fun clearSelection() {
        selection.value = persistentSetOf()
    }

    override fun forward(ids: Collection<String>) {
        if (ids.isEmpty()) return
        effects.trySend(ConversationEffect.Navigate(AetherDestination.Forward(ids.toList())))
        clearSelection()
    }

    fun forwardSelected() = forward(selection.value)

    /** Copy / Share of the selection, oldest first. */
    fun selectionText(items: List<MessageUiModel>): String {
        val selected = items.filter { it.id in selection.value }.sortedBy { it.timestampMillis }
        return selected.mapNotNull { it.copyableText }.joinToString("\n")
    }

    override fun copySelected(items: List<MessageUiModel>) {
        effects.trySend(ConversationEffect.CopyText(selectionText(items)))
        clearSelection()
    }

    override fun shareSelected(items: List<MessageUiModel>) {
        effects.trySend(ConversationEffect.ShareText(selectionText(items)))
        clearSelection()
    }

    /** Stars the selection, or un-stars it when every selected message is already starred. */
    override fun starSelected(items: List<MessageUiModel>) {
        val selected = items.filter { it.id in selection.value }
        setStarred(selected.map { it.id }, starred = selected.any { !it.isStarred })
        clearSelection()
    }

    // endregion
    // region Scrolling & read state

    /** Scrolls to a loaded [messageId] (reply quote, pinned banner) with a highlight pulse. */
    override fun onJumpTo(messageId: String) {
        if (Ulid.parseOrNull(messageId) == null) return
        effects.trySend(ConversationEffect.ScrollToMessage(messageId))
        highlightJob?.cancel()
        highlightJob = viewModelScope.launch {
            highlight.value = messageId
            delay(HIGHLIGHT_MILLIS)
            highlight.value = null
        }
    }

    /** Re-anchors the pager around [messageId] when it is not among the loaded pages, then scrolls to it. */
    override fun loadAround(messageId: String) {
        val id = Ulid.parseOrNull(messageId) ?: return
        viewModelScope.launch {
            anchor.value = messages.timelinePositionOf(id)
            onJumpTo(messageId)
        }
    }

    /** Back to the live edge (jump-to-bottom FAB). */
    override fun resetAnchor() {
        anchor.value = null
    }

    /** Called while the newest messages are visible: clears unread, starts disappearing timers, sends read receipts. */
    override fun onReadUpTo(newest: MessageUiModel?, visibleIncoming: List<MessageUiModel>) {
        if (newest == null) return
        val snap = snapshot.value ?: return
        if (snap.chat.unreadCount == 0 && snap.chat.lastReadMessageId?.toString() == newest.id) return
        viewModelScope.launch {
            val receipts = visibleIncoming.filter { !it.isOutgoing && it.senderId != null && it.kind != MessageKind.SYSTEM }
                .groupBy({ requireNotNull(it.senderId) }, { Ulid.parse(it.id) })
            chats.markRead(chatId, Ulid.parseOrNull(newest.id), receipts)
        }
    }

    // endregion

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    private fun MessageWithRelations.toReplyPreview() = ReplyPreviewUi(
        messageId = message.id.toString(),
        authorId = message.senderUserId,
        isOwn = message.isOutgoing,
        snippet = message.body.orEmpty().take(SNIPPET),
        kind = MessageUiMapper.kindOf(message.type, this),
    )

    companion object {
        const val ARG_CHAT_ID = "chatId"
        const val ARG_FOCUS = "focusMessageId"
        const val ARG_START_VOICE_NOTE = "startVoiceNote"
        private const val STOP_TIMEOUT_MILLIS = 5_000L
        private const val LINK_DEBOUNCE_MILLIS = 600L
        private const val DRAFT_DEBOUNCE_MILLIS = 400L
        private const val TYPING_IDLE_MILLIS = 5_000L
        private const val HIGHLIGHT_MILLIS = 1_600L
        private const val SNIPPET = 120
        private const val MAX_THREAD_AVATARS = 3

        /** Unread backlogs larger than this open anchored at the first unread message instead of the live edge. */
        const val UNREAD_ANCHOR_THRESHOLD = 40
    }
}
