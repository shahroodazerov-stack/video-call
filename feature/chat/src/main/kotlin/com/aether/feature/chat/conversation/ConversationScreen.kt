package com.aether.feature.chat.conversation

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedCounter
import com.aether.core.designsystem.matter.recede
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.sheet.AetherMessageActionOverlay
import com.aether.core.designsystem.sheet.AetherSheet
import com.aether.core.designsystem.sheet.MessageAction
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.designsystem.wallpaper.BubbleRaftState
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import com.aether.core.designsystem.wallpaper.RaftPopHaptic
import com.aether.core.designsystem.wallpaper.rememberBubbleRaftState
import com.aether.core.media.gallery.GalleryPickerSheet
import com.aether.core.media.playback.VoiceMiniPlayer
import com.aether.core.media.sticker.StickerDrawer
import com.aether.core.media.trim.VideoTrimmerScreen
import com.aether.core.media.voice.VoiceRecorderBar
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.ReminderPreset
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.components.BlockedBar
import com.aether.feature.chat.conversation.components.ComposerCallbacks
import com.aether.feature.chat.conversation.components.ComposerDock
import com.aether.feature.chat.conversation.components.ComposerDrawer
import com.aether.feature.chat.conversation.components.ConversationHeader
import com.aether.feature.chat.conversation.components.DayChip
import com.aether.feature.chat.conversation.components.DayDividerRow
import com.aether.feature.chat.conversation.components.ExpressionDrawer
import com.aether.feature.chat.conversation.components.JumpToBottomFab
import com.aether.feature.chat.conversation.components.KeyChangeBanner
import com.aether.feature.chat.conversation.components.LiveShareRoute
import com.aether.feature.chat.conversation.components.MessageBubblePreview
import com.aether.feature.chat.conversation.components.MessageContentActions
import com.aether.feature.chat.conversation.components.MessageRow
import com.aether.feature.chat.conversation.components.MessageRowCallbacks
import com.aether.feature.chat.conversation.components.MessageRowState
import com.aether.feature.chat.conversation.components.PinnedBanner
import com.aether.feature.chat.conversation.components.ReadOnlyBar
import com.aether.feature.chat.conversation.components.RecordMode
import com.aether.feature.chat.conversation.components.RequestBar
import com.aether.feature.chat.conversation.components.SystemNoticeRow
import com.aether.feature.chat.conversation.components.UnreadDividerRow
import com.aether.feature.chat.emoji.EmojiCatalog
import com.aether.feature.chat.media.ChatMediaViewModel
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.model.ContactUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.ReplyPreviewUi
import com.aether.feature.chat.model.TimelineItem
import com.aether.feature.chat.sheets.AttachContent
import com.aether.feature.chat.sheets.ChecklistComposerContent
import com.aether.feature.chat.sheets.DateTimePicker
import com.aether.feature.chat.sheets.DeleteContent
import com.aether.feature.chat.sheets.EditHistoryContent
import com.aether.feature.chat.sheets.EmojiPicker
import com.aether.feature.chat.sheets.MessageInfoContent
import com.aether.feature.chat.sheets.PollComposerContent
import com.aether.feature.chat.sheets.ReactorsContent
import com.aether.feature.chat.sheets.ReminderContent
import com.aether.feature.chat.sheets.SendOptionsContent
import com.aether.feature.chat.sheets.VotersContent
import com.aether.feature.chat.ui.ChatFormatters
import com.aether.feature.chat.ui.rememberChatFormatters
import java.time.Instant
import java.time.ZoneId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Sheets the conversation can show (one at a time). */
sealed interface ConversationSheet {
    data object None : ConversationSheet

    data class ReactionPicker(val message: MessageUiModel) : ConversationSheet

    data class Reactors(val message: MessageUiModel) : ConversationSheet

    data class EditHistory(val message: MessageUiModel) : ConversationSheet

    data class Info(val message: MessageUiModel) : ConversationSheet

    data class Voters(val message: MessageUiModel) : ConversationSheet

    data class Remind(val message: MessageUiModel) : ConversationSheet

    data class Delete(val ids: List<String>, val canRevoke: Boolean) : ConversationSheet

    data object SendOptions : ConversationSheet

    data object Schedule : ConversationSheet

    data object Languages : ConversationSheet
    data object Nearby : ConversationSheet
    data object CheckIn : ConversationSheet
    data object Attach : ConversationSheet

    data object Poll : ConversationSheet

    data object Checklist : ConversationSheet
}

/** Everything the screen can ask for; built from the view models by [ConversationRoute], faked in UI tests. */
@Suppress("LongParameterList")
class ConversationActions(
    val vm: ConversationCommands,
    val onBack: () -> Unit,
    val onNavigate: (AetherDestination) -> Unit,
    val now: () -> Instant = Instant::now,
    val onPickGallery: () -> Unit = {},
    val onPickDocument: () -> Unit = {},
    val stickerDrawer: (@Composable () -> Unit)? = null,
)

/** View-model surface used by the screen (the real [ConversationViewModel] implements it). */
interface ConversationCommands {
    fun onTextChange(text: String)
    fun draftCheckIn(text: String) = onTextChange(text)
    fun send(silent: Boolean = false, scheduleAt: Instant? = null, viewOnce: Boolean = false)
    fun sendContent(content: OutgoingContent, silent: Boolean = false, scheduleAt: Instant? = null)
    fun startReply(message: MessageUiModel)
    fun cancelReply()

    fun dismissLinkPreview()

    fun pickMention(mention: MentionUi)

    fun replyPrivately(message: MessageUiModel)
    fun startEdit(message: MessageUiModel)
    fun cancelEdit()
    fun onRecording(active: Boolean, video: Boolean)
    fun toggleReaction(message: MessageUiModel, emoji: String)
    fun quickReact(message: MessageUiModel)
    fun setQuickReaction(emoji: String)
    fun insertEmoji(glyph: String)
    fun loadEmojiCatalog()
    fun receiptsOf(messageId: String): Flow<ImmutableList<ReceiptUi>>

    fun reactorsOf(messageId: String): Flow<ImmutableList<ReactorUi>>
    fun votersOf(messageId: String): Flow<ImmutableList<VoterUi>>
    fun editHistory(messageId: String): Flow<ImmutableList<EditVersionUi>>
    fun setStarred(ids: Collection<String>, starred: Boolean)
    fun pin(message: MessageUiModel, pinned: Boolean)
    fun unpin(messageId: String)
    fun revoke(ids: Collection<String>)
    fun deleteForMe(ids: Collection<String>)
    fun retry(message: MessageUiModel)
    fun remind(message: MessageUiModel, preset: ReminderPreset)
    fun remindAt(message: MessageUiModel, at: Instant)
    fun vote(message: MessageUiModel, options: Set<Int>)
    fun closePoll(message: MessageUiModel)
    fun addChecklistItem(message: MessageUiModel, text: String)
    fun toggleChecklistItem(message: MessageUiModel, itemId: String, checked: Boolean)
    fun removeChecklistItem(message: MessageUiModel, itemId: String)
    fun openViewOnce(message: MessageUiModel)
    fun closeViewOnce()
    fun toggleSelection(id: String)
    fun clearSelection()
    fun forward(ids: Collection<String>)
    fun copySelected(items: List<MessageUiModel>)
    fun shareSelected(items: List<MessageUiModel>)
    fun starSelected(items: List<MessageUiModel>)
    fun onJumpTo(messageId: String)
    fun loadAround(messageId: String)
    fun resetAnchor()
    fun onReadUpTo(newest: MessageUiModel?, visibleIncoming: List<MessageUiModel>)
    fun openInfo()
    fun openSafetyNumber()

    /** Accepts the peer's new identity key and releases the sends held for it. */
    fun acceptNewSafetyNumber()

    /** Unblocks the 1:1 peer from the blocked banner that replaces the composer. */
    fun unblockPeer()

    /** Moves this message request into the inbox. */
    fun acceptRequest()

    /** Deletes this message request (and blocks its sender when [block]). */
    fun declineRequest(block: Boolean)
    fun startCall(video: Boolean)
    fun openScheduled()
    fun openThread(message: MessageUiModel)
    fun openMedia(message: MessageUiModel, index: Int = 0)
}

@Composable
fun ConversationRoute(
    onNavigate: (AetherDestination) -> Unit,
    onBack: () -> Unit,
    viewModel: ConversationViewModel = hiltViewModel(),
    media: ChatMediaViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val items = viewModel.timeline.collectAsLazyPagingItems()
    val catalog by viewModel.emojiCatalogState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    var toast by remember { mutableStateOf<Int?>(null) }
    val shareTitle = stringResource(R.string.chat_share_title)
    SecureChatWindow(viewModel.chatId.toString())
    LifecycleResumeEffect(viewModel) {
        viewModel.onVisible(true)
        onPauseOrDispose { viewModel.onVisible(false) }
    }
    val startVoiceNote = remember(viewModel) { viewModel.consumeVoiceNoteRequest() }
    var galleryOpen by remember { mutableStateOf(false) }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) media.sendDocuments(uris)
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(startVoiceNote) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (startVoiceNote && !granted) micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(media) { media.notices.collect { toast = it } }
    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is ConversationEffect.Navigate -> onNavigate(effect.destination)
                is ConversationEffect.ShowMessage -> toast = effect.text
                is ConversationEffect.CopyText -> {
                    clipboard.copyText(effect.text)
                    toast = R.string.chat_copied
                }
                is ConversationEffect.ShareText -> context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, effect.text),
                        shareTitle,
                    ),
                )
                is ConversationEffect.ScrollToMessage -> scrollToMessage(listState, items, effect.messageId, viewModel::loadAround)
                ConversationEffect.MessageSent -> listState.animateScrollToItem(0)
                ConversationEffect.Close -> onBack()
            }
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalChatMediaHost provides media) {
        ConversationScreen(
            state = state,
            items = items,
            emojiCatalog = catalog,
            actions = ConversationActions(
                vm = viewModel,
                onBack = onBack,
                onNavigate = onNavigate,
                onPickGallery = { galleryOpen = true },
                onPickDocument = { documents.launch(arrayOf("*/*")) },
                stickerDrawer = { StickerPane(media, viewModel::takeReplyForSend) },
            ),
            listState = listState,
            toast = toast,
            onToastShown = { toast = null },
            startVoiceNote = startVoiceNote,
            miniPlayer = { VoiceMiniPlayer(media.playback, Modifier.padding(top = 4.dp)) },
            liveShare = { LiveShareRoute() },
            voiceBar = { onClose ->
                Column {
                    VoiceRecorderBar(
                        controller = media.recorder,
                        onSend = { note ->
                            media.sendVoiceNote(note, viewModel.takeReplyForSend())
                            onClose()
                        },
                    )
                    val recording by media.recorder.state.collectAsStateWithLifecycle()
                    if (recording.phase == com.aether.core.media.voice.VoiceRecordingPhase.Review &&
                        state.composer.text.isEmpty() && state.composer.editing == null
                    ) {
                        ExperimentalNote(media, state.composer.replyTo?.messageId) {
                            viewModel.takeReplyForSend()
                            onClose()
                        }
                        DictationDraft(media) { words ->
                            val draft = viewModel.uiState.value.composer
                            if (draft.text.isEmpty() && draft.editing == null) {
                                viewModel.onTextChange(words)
                                onClose()
                            }
                        }
                    }
                }
            },
        )
        ChatGallerySheet(
            visible = galleryOpen,
            media = media,
            onDismiss = { galleryOpen = false },
        )
        val trim by media.trimming.collectAsStateWithLifecycle()
        trim?.let { request ->
            BackHandler(onBack = media::cancelTrim)
            Box(Modifier.fillMaxSize().testTag("chat-trimmer")) {
                VideoTrimmerScreen(
                    source = request.uri,
                    trimmer = media.trimmer,
                    preset = request.preset,
                    onDone = media::sendTrimmed,
                    modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                )
                AetherPebble(
                    onClick = media::cancelTrim,
                    contentDescription = stringResource(R.string.chat_trim_cancel),
                    modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp).testTag("chat-trimmer-close"),
                    style = PebbleStyle.Glass,
                ) { Icon(AetherIcon.Close.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
            }
        }
    }
}

/** The drawer's sticker & GIF tab; picks go out as replies when a reply is being composed. */
@Composable
private fun StickerPane(media: ChatMediaViewModel, takeReply: () -> String?) {
    val library by media.stickerState.collectAsStateWithLifecycle()
    LaunchedEffect(media) { media.loadStickers() }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(media::createSticker) }
    StickerDrawer(
        state = library,
        images = media.stickerImages,
        gifs = media.gifs,
        onSticker = { media.sendSticker(it, takeReply()) },
        onToggleFavorite = media::toggleFavorite,
        onGif = { media.sendGif(it, takeReply()) },
        onCreateFromPhoto = { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        modifier = Modifier.fillMaxSize(),
    )
}

/** The attach sheet's Gallery action: the gallery picker, animated in and out like every chat sheet. */
@Composable
private fun ChatGallerySheet(visible: Boolean, media: ChatMediaViewModel, onDismiss: () -> Unit) {
    val state = rememberAetherSheetState(
        initial = SheetDetent.Hidden,
        detents = persistentListOf(SheetDetent.Hidden, SheetDetent.Half, SheetDetent.Expanded),
    )
    val motion = AetherTheme.motion
    LaunchedEffect(visible) { state.animateTo(if (visible) SheetDetent.Expanded else SheetDetent.Hidden, motion.sheetDetent()) }
    if (visible || state.isVisible) {
        GalleryPickerSheet(
            state = state,
            gallery = media.gallery,
            thumbnails = media.thumbnails,
            network = media.network,
            onSend = { selection ->
                media.sendGallery(selection)
                onDismiss()
            },
            onDismiss = onDismiss,
            captions = true,
        )
    }
}

/** Scrolls to a loaded message; otherwise re-anchors the pager once and waits for the row to arrive. */
private suspend fun scrollToMessage(
    listState: LazyListState,
    items: LazyPagingItems<TimelineItem>,
    id: String,
    loadAround: (String) -> Unit,
) {
    val index = TimelineMath.indexOfMessage(items.itemSnapshotList, id)
    if (index >= 0) {
        listState.animateScrollToItem(index)
        return
    }
    val arrived = withTimeoutOrNull(JUMP_WAIT_MILLIS) {
        snapshotFlow { TimelineMath.indexOfMessage(items.itemSnapshotList, id) }.filter { it >= 0 }.first()
    }
    if (arrived != null) listState.scrollToItem(arrived) else loadAround(id)
}

/**
 * The conversation: wallpaper, floating header, pinned messages, the timeline with its days, the way back down, the
 * composer, the lifted message with its actions, the selection bar and every sheet. Stateless apart from transient UI
 * state; all writes go to [actions].
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
fun ConversationScreen(
    state: ConversationUiState,
    items: LazyPagingItems<TimelineItem>,
    emojiCatalog: EmojiCatalog?,
    actions: ConversationActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    toast: Int? = null,
    onToastShown: () -> Unit = {},
    voiceBar: (@Composable (onClose: () -> Unit) -> Unit)? = null,
    startVoiceNote: Boolean = false,
    miniPlayer: @Composable () -> Unit = {},
    liveShare: @Composable () -> Unit = {},
) {
    val vm = actions.vm
    val formatters = rememberChatFormatters()
    val scope = rememberCoroutineScope()
    val haptics = AetherTheme.haptics
    var overlay by remember { mutableStateOf<Pair<MessageUiModel, Rect>?>(null) }
    var sheet by remember { mutableStateOf<ConversationSheet>(ConversationSheet.None) }
    var drawer by remember { mutableStateOf(ComposerDrawer.NONE) }
    var recordMode by remember { mutableStateOf(RecordMode.VOICE) }
    var recordingVoice by remember { mutableStateOf(false) }
    LaunchedEffect(startVoiceNote) {
        if (startVoiceNote && voiceBar != null) {
            recordingVoice = true
            vm.onRecording(active = true, video = false)
        }
    }
    val header = state.header
    val isGroup = header?.isGroup == true
    val you = stringResource(R.string.chat_you)
    val replyAuthor: (ReplyPreviewUi) -> String = { reply -> if (reply.isOwn) you else authorName(items, reply.authorId) }
    val uriHandler = LocalUriHandler.current
    val mediaHost = LocalChatMediaHost.current
    val hostContext = LocalContext.current

    InitialUnreadScroll(items, listState)
    FollowIncoming(items, listState)
    ReadMarking(items, listState, vm)

    val contentActions = remember(vm, mediaHost) {
        MessageContentActions(
            onVote = vm::vote,
            onClosePoll = vm::closePoll,
            onShowVoters = { sheet = ConversationSheet.Voters(it) },
            onChecklistToggle = vm::toggleChecklistItem,
            onChecklistAdd = vm::addChecklistItem,
            onChecklistRemove = vm::removeChecklistItem,
            onOpenMedia = { message, index -> vm.openMedia(message, index) },
            onOpenViewOnce = vm::openViewOnce,
            onOpenLocation = { uriHandler.openUri("geo:${it.latitude},${it.longitude}") },
            onOpenContact = { contact ->
                val user = contact.aetherUserId
                if (user != null) actions.onNavigate(AetherDestination.ContactInfo(user)) else saveContact(hostContext, contact)
            },
            onOpenEvent = { message -> actions.onNavigate(AetherDestination.CalendarEvent(message.chatId, message.id)) },
            onOpenLink = { uriHandler.openUri(it) },
            onPlayVoice = { message -> mediaHost?.playVoice(message, voiceRun(message, items.itemSnapshotList)) },
        )
    }
    val raft = rememberBubbleRaftState()
    val rowCallbacks = MessageRowCallbacks(
        onTap = { if (state.isSelecting) vm.toggleSelection(it.id) },
        onTapBeside = { at -> raft.popInWindow(at).also { if (it) haptics.perform(RaftPopHaptic) } },
        onDoubleTap = {
            haptics.onReactionPop()
            vm.quickReact(it)
        },
        onLongPress = { message, bounds ->
            if (state.isSelecting) vm.toggleSelection(message.id) else overlay = message to bounds
        },
        onSwipeReply = vm::startReply,
        onQuoteClick = vm::onJumpTo,
        onToggleReaction = vm::toggleReaction,
        onShowReactors = { sheet = ConversationSheet.Reactors(it) },
        onRetry = vm::retry,
        onOpenThread = vm::openThread,
        replyAuthor = replyAuthor,
        content = contentActions,
    )

    AetherScaffold(
        modifier = modifier.testTag("conversation"),
        background = { AetherChatWallpaper(raft = raft) },
        topBar = {
            Column(Modifier.recede(overlay != null)) {
                if (state.isSelecting) {
                    SelectionBar(state, items, vm, onDelete = { ids, canRevoke -> sheet = ConversationSheet.Delete(ids, canRevoke) })
                } else if (header != null) {
                    ConversationHeader(
                        header = header,
                        formatters = formatters,
                        onBack = actions.onBack,
                        onOpenInfo = vm::openInfo,
                        onVerify = vm::openSafetyNumber,
                        onCall = vm::startCall,
                    )
                }
                if (header?.keyChangePending == true) {
                    KeyChangeBanner(header.title, onAccept = vm::acceptNewSafetyNumber, onView = vm::openSafetyNumber)
                }
                PinnedBanner(state.pinned, onJump = vm::onJumpTo, onUnpin = vm::unpin)
                miniPlayer()
                liveShare()
                OfflinePill(state.isOffline)
            }
        },
        bottomBar = {
            if (recordingVoice && voiceBar != null) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    voiceBar {
                        recordingVoice = false
                        vm.onRecording(active = false, video = false)
                    }
                }
            } else if (header?.isBlocked == true) {
                BlockedBar(onUnblock = vm::unblockPeer)
            } else if (header?.isRequest == true) {
                RequestBar(
                    name = header.title,
                    onAccept = vm::acceptRequest,
                    onReport = { header.peerUserId?.let { actions.onNavigate(AetherDestination.Report(it, header.chatId)) } },
                    onBlock = { vm.declineRequest(block = true) },
                    onDelete = { vm.declineRequest(block = false) },
                )
            } else if (header?.readOnly != null) {
                ReadOnlyBar(header.readOnly)
            } else if (!state.isSelecting) {
                ComposerDock(
                    state = state.composer,
                    recordMode = recordMode,
                    drawer = drawer,
                    replyAuthor = state.composer.replyTo?.let(replyAuthor),
                    callbacks = ComposerCallbacks(
                        onTextChange = vm::onTextChange,
                        onSend = { vm.send() },
                        onSendOptions = { sheet = ConversationSheet.SendOptions },
                        onCancelReply = vm::cancelReply,
                        onDismissLink = vm::dismissLinkPreview,
                        onMention = vm::pickMention,
                        onCancelEdit = vm::cancelEdit,
                        onAttach = { sheet = ConversationSheet.Attach },
                        onRecord = { mode ->
                            if (mode == RecordMode.VOICE) {
                                if (voiceBar != null) {
                                    recordingVoice = true
                                    vm.onRecording(active = true, video = false)
                                }
                            } else {
                                actions.onNavigate(AetherDestination.Camera(header?.chatId, videoCircle = true))
                            }
                        },
                        onToggleRecordMode = {
                            recordMode = if (recordMode == RecordMode.VOICE) RecordMode.VIDEO_CIRCLE else RecordMode.VOICE
                        },
                        onOpenScheduled = vm::openScheduled,
                        onToggleDrawer = {
                            drawer = if (drawer == ComposerDrawer.NONE) ComposerDrawer.EMOJI else ComposerDrawer.NONE
                            if (drawer == ComposerDrawer.EMOJI) vm.loadEmojiCatalog()
                        },
                    ),
                    drawerContent = {
                        AetherTray(Modifier.fillMaxSize().padding(horizontal = 10.dp), matter = AetherTheme.matter.raised) {
                            ExpressionDrawer(stickers = actions.stickerDrawer) {
                                EmojiPicker(emojiCatalog, state.recentEmoji, onPick = vm::insertEmoji)
                            }
                        }
                    },
                )
            }
        },
        overlay = {
            Overlays(
                state,
                overlay,
                sheet,
                formatters,
                rowCallbacks,
                actions,
                emojiCatalog,
                onOverlay = { overlay = it },
                onSheet = { sheet = it },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().popsRaft(raft).recede(overlay != null)) {
            Timeline(items, state, isGroup, formatters, rowCallbacks, listState, padding)
            DatePill(items, listState, formatters, Modifier.align(Alignment.TopCenter).padding(top = padding.calculateTopPadding()))
            val showFab by remember { derivedStateOf { TimelineMath.showJumpFab(listState.firstVisibleItemIndex) } }
            JumpToBottomFab(
                visible = showFab,
                unread = state.unreadCount,
                onClick = {
                    vm.resetAnchor()
                    scope.launch { listState.animateScrollToItem(0) }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = padding.calculateBottomPadding() + 8.dp),
            )
            Toast(toast, onToastShown, Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding() + 12.dp))
        }
    }
    state.viewOnce?.let { ViewOnceViewer(it, onClose = vm::closeViewOnce) }
}

/** Lets a tap where there are no messages pop the bubble of the wallpaper under it. */
@Composable
private fun Modifier.popsRaft(raft: BubbleRaftState): Modifier {
    if (AetherTheme.wallpaper.film != FilmWallpaper.Raft) return this
    val haptics = AetherTheme.haptics
    return pointerInput(raft, haptics) {
        detectTapGestures { at -> if (raft.pop(at)) haptics.perform(RaftPopHaptic) }
    }
}

@Composable
private fun Timeline(
    items: LazyPagingItems<TimelineItem>,
    state: ConversationUiState,
    isGroup: Boolean,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    listState: LazyListState,
    padding: PaddingValues,
) {
    val arrivals = remember { Arrivals() }
    arrivals.see(items.itemSnapshotList)
    val moves = arrivals.moves
    var settled by remember { mutableIntStateOf(moves) }
    LaunchedEffect(moves) {
        delay(GLIDE_MILLIS)
        settled = moves
    }
    val spring = AetherTheme.motion.swipeSnap<IntOffset>()
    LazyColumn(
        state = listState,
        reverseLayout = true,
        contentPadding = PaddingValues(top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 8.dp),
        modifier = Modifier.fillMaxSize().testTag("timeline"),
    ) {
        // Rows may be laid out before this screen recomposes, so the newest ones are looked at here as well.
        arrivals.see(items.itemSnapshotList)
        val glide = if (arrivals.moves != settled) spring else null
        items(
            count = items.itemCount,
            key = items.itemKey { it.key },
            contentType = items.itemContentType { it.contentType },
        ) { index ->
            val place = Modifier.animateItem(fadeInSpec = null, placementSpec = glide)
            when (val item = items[index]) {
                is TimelineItem.Message -> if (item.message.kind == MessageKind.SYSTEM) {
                    SystemNoticeRow(item.message, formatters, place)
                } else {
                    val message = item.message
                    val position = TimelineMath.clusterPosition(items.peekOrNull(index - 1), message, items.peekOrNull(index + 1))
                    MessageRow(
                        message = message,
                        state = MessageRowState(
                            position = position,
                            showSender = TimelineMath.showsSender(isGroup, message, position),
                            highlighted = state.highlightedMessageId == message.id,
                            selecting = state.isSelecting,
                            selected = message.id in state.selection,
                            threadParticipants = state.threadParticipants[message.id] ?: persistentListOf(),
                            lands = remember(message.id) { arrivals.lands(message.id) },
                        ),
                        formatters = formatters,
                        callbacks = callbacks,
                        modifier = place,
                    )
                }
                is TimelineItem.DayDivider -> DayDividerRow(formatters.day(item.epochDay), place)
                is TimelineItem.UnreadDivider -> UnreadDividerRow(item.count, place)
                null -> Box(Modifier.fillMaxWidth().padding(vertical = 24.dp))
            }
        }
    }
}

private fun LazyPagingItems<TimelineItem>.peekOrNull(index: Int): TimelineItem? = if (index in 0 until itemCount) peek(index) else null

private fun authorName(items: LazyPagingItems<TimelineItem>, userId: String?): String {
    if (userId == null) return ""
    return items.itemSnapshotList.firstNotNullOfOrNull { row ->
        (row as? TimelineItem.Message)?.message?.takeIf { it.senderId == userId }?.senderName
    }
        ?: userId.take(SHORT_ID)
}

/** [message] plus the voice notes that directly follow it (newer rows, oldest first) play as one run. */
internal fun voiceRun(message: MessageUiModel, snapshot: List<TimelineItem?>): List<MessageUiModel> {
    val start = TimelineMath.indexOfMessage(snapshot, message.id)
    if (start < 0) return listOf(message)
    val run = mutableListOf(message)
    var i = start - 1
    while (i >= 0) {
        val next = (snapshot[i] as? TimelineItem.Message)?.message ?: break
        if (next.kind != message.kind || next.isRevoked) break
        run += next
        i--
    }
    return run
}

/** Stable paging keys keep the old row anchored when index zero changes. Follow new
 * arrivals only at the live edge. Preserve history position and active gestures. */
@Composable
private fun FollowIncoming(items: LazyPagingItems<TimelineItem>, listState: LazyListState) {
    val current = rememberUpdatedState(items)
    LaunchedEffect(listState) {
        var previous: String? = null
        snapshotFlow { (current.value.itemSnapshotList.firstOrNull() as? TimelineItem.Message)?.message }
            .collect { newest ->
                if (newest == null) return@collect
                val changed = previous != null && previous != newest.id
                previous = newest.id
                if (
                    changed && !newest.isOutgoing && !listState.isScrollInProgress &&
                    listState.firstVisibleItemIndex <= TimelineMath.LIVE_EDGE_ROWS
                ) {
                    listState.scrollToItem(0)
                }
            }
    }
}

@Composable
private fun InitialUnreadScroll(items: LazyPagingItems<TimelineItem>, listState: LazyListState) {
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (done) return@LaunchedEffect
        val index = withTimeoutOrNull(UNREAD_WAIT_MILLIS) {
            snapshotFlow { TimelineMath.indexOfUnreadDivider(items.itemSnapshotList) }.filter { it >= 0 }.first()
        }
        if (index != null && index > TimelineMath.LIVE_EDGE_ROWS) listState.scrollToItem(index)
        done = true
    }
}

@Composable
private fun ReadMarking(items: LazyPagingItems<TimelineItem>, listState: LazyListState, vm: ConversationCommands) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(items, listState, lifecycle) {
        val readable = snapshotFlow {
            if (listState.firstVisibleItemIndex > TimelineMath.LIVE_EDGE_ROWS || items.itemCount == 0) {
                null
            } else {
                val visible = listState.layoutInfo.visibleItemsInfo.map { it.index }
                val range = (visible.minOrNull() ?: 0)..(visible.maxOrNull() ?: 0)
                TimelineMath.readCandidates(items.itemSnapshotList, range)
            }
        }
            .distinctUntilChanged { a, b -> a?.first?.id == b?.first?.id && a?.second?.size == b?.second?.size }
        // The screen stays composed behind another app or a locked phone: nothing is read until it is on screen again.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            readable.collect { candidates -> candidates?.let { (newest, incoming) -> vm.onReadUpTo(newest, incoming) } }
        }
    }
}

@Composable
private fun DatePill(items: LazyPagingItems<TimelineItem>, listState: LazyListState, formatters: ChatFormatters, modifier: Modifier) {
    val zone = remember { ZoneId.systemDefault() }
    val day by remember {
        derivedStateOf {
            val top = listState.layoutInfo.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
            TimelineMath.pillDay(items.itemSnapshotList, top, zone)
        }
    }
    AnimatedVisibility(
        listState.isScrollInProgress && day != null,
        modifier = modifier.padding(top = 8.dp),
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        day?.let { DayChip(formatters.day(it), Modifier.testTag("date-pill")) }
    }
}

@Composable
private fun OfflinePill(offline: Boolean) {
    AnimatedVisibility(offline, enter = fadeIn(), exit = fadeOut()) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            DayChip(stringResource(R.string.chat_offline_banner), Modifier.testTag("offline-pill"))
        }
    }
}

@Composable
private fun Toast(text: Int?, onShown: () -> Unit, modifier: Modifier) {
    LaunchedEffect(text) {
        if (text != null) {
            kotlinx.coroutines.delay(TOAST_MILLIS)
            onShown()
        }
    }
    AnimatedVisibility(text != null, modifier = modifier, enter = fadeIn(), exit = fadeOut()) {
        text?.let { DayChip(stringResource(it), Modifier.testTag("toast")) }
    }
}

@Composable
private fun SelectionBar(
    state: ConversationUiState,
    items: LazyPagingItems<TimelineItem>,
    vm: ConversationCommands,
    onDelete: (List<String>, Boolean) -> Unit,
) {
    val selected = items.itemSnapshotList.mapNotNull { (it as? TimelineItem.Message)?.message }.filter { it.id in state.selection }
    val loaded = items.itemSnapshotList.mapNotNull { (it as? TimelineItem.Message)?.message }
    val caps = MessageActions.selection(selected, state.header?.canModerate == true)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp).testTag("selection-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        SelectionPebble(AetherIcon.Close, R.string.chat_clear_selection, onClick = vm::clearSelection)
        val count = pluralStringResource(R.plurals.chat_selected, state.selection.size, state.selection.size)
        Box(Modifier.weight(1f).clearAndSetSemantics { contentDescription = count }, contentAlignment = Alignment.Center) {
            SculptedCounter("${state.selection.size}", size = 30.sp)
        }
        if (caps.canForward) {
            SelectionPebble(
                AetherIcon.Forward,
                R.string.chat_action_forward,
                Modifier.testTag("selection-forward"),
            ) { vm.forward(state.selection) }
        }
        SelectionPebble(
            AetherIcon.Star,
            if (caps.allStarred) R.string.chat_action_unstar else R.string.chat_action_star,
            Modifier.testTag("selection-star"),
        ) { vm.starSelected(loaded) }
        if (caps.canCopy) {
            SelectionPebble(AetherIcon.Copy, R.string.chat_action_copy, Modifier.testTag("selection-copy")) { vm.copySelected(loaded) }
            SelectionPebble(AetherIcon.Share, R.string.chat_action_share, Modifier.testTag("selection-share")) { vm.shareSelected(loaded) }
        }
        SelectionPebble(AetherIcon.Delete, R.string.chat_action_delete, Modifier.testTag("selection-delete"), PebbleStyle.Danger) {
            onDelete(state.selection.toList(), caps.canRevoke)
        }
    }
}

@Composable
private fun SelectionPebble(
    icon: AetherIcon,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    style: PebbleStyle = PebbleStyle.Quiet,
    onClick: () -> Unit,
) {
    AetherPebble(onClick, stringResource(label), modifier, size = 46.dp, style = style) {
        Icon(icon.image, contentDescription = null, modifier = Modifier.size(20.dp))
    }
}

@Composable
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
private fun Overlays(
    state: ConversationUiState,
    overlay: Pair<MessageUiModel, Rect>?,
    sheet: ConversationSheet,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    actions: ConversationActions,
    emojiCatalog: EmojiCatalog?,
    onOverlay: (Pair<MessageUiModel, Rect>?) -> Unit,
    onSheet: (ConversationSheet) -> Unit,
) {
    val vm = actions.vm
    val target = overlay?.first
    val isPinned = target != null && state.pinned.any { it.messageId == target.id }
    val menu = target?.let { MessageActions.forMessage(it, isPinned, inGroup = state.header.isMemberChat()) }.orEmpty()
    val menuActions = menu.map { MessageAction(it.name, stringResource(it.label), it.icon, it.destructive) }.toImmutableList()
    val dismiss = { onOverlay(null) }
    AetherMessageActionOverlay(
        visible = target != null,
        anchorBounds = overlay?.second ?: Rect.Zero,
        isOutgoing = target?.isOutgoing == true,
        reactions = if (target?.isRevoked == false) state.quickBar else persistentListOf(),
        actions = menuActions,
        onReaction = { emoji -> target?.let { vm.toggleReaction(it, emoji) }; dismiss() },
        onAction = { action ->
            dismiss()
            if (target != null) {
                when (MessageActionId.valueOf(action.id)) {
                    MessageActionId.MORE_REACTIONS -> {
                        vm.loadEmojiCatalog()
                        onSheet(ConversationSheet.ReactionPicker(target))
                    }
                    MessageActionId.REPLY -> vm.startReply(target)
                    MessageActionId.REPLY_PRIVATELY -> vm.replyPrivately(target)
                    MessageActionId.THREAD -> vm.openThread(target)
                    MessageActionId.FORWARD -> vm.forward(listOf(target.id))
                    MessageActionId.COPY -> {
                        vm.toggleSelection(target.id)
                        vm.copySelected(listOf(target))
                    }
                    MessageActionId.EDIT -> vm.startEdit(target)
                    MessageActionId.INFO -> onSheet(ConversationSheet.Info(target))
                    MessageActionId.HISTORY -> onSheet(ConversationSheet.EditHistory(target))
                    MessageActionId.STAR -> vm.setStarred(listOf(target.id), true)
                    MessageActionId.UNSTAR -> vm.setStarred(listOf(target.id), false)
                    MessageActionId.PIN -> vm.pin(target, true)
                    MessageActionId.UNPIN -> vm.pin(target, false)
                    MessageActionId.REMIND -> onSheet(ConversationSheet.Remind(target))
                    MessageActionId.RETRY -> vm.retry(target)
                    MessageActionId.SELECT -> vm.toggleSelection(target.id)
                    MessageActionId.REPORT -> target.senderId?.let {
                        actions.onNavigate(AetherDestination.Report(it, state.header?.chatId, target.id))
                    }
                    MessageActionId.DELETE -> {
                        val canRevoke = MessageActions.canRevoke(listOf(target), state.header?.canModerate == true)
                        onSheet(ConversationSheet.Delete(listOf(target.id), canRevoke))
                    }
                }
            }
        },
        onDismiss = dismiss,
        selectedReaction = target?.reactions?.firstOrNull { it.includesSelf }?.emoji,
    ) {
        target?.let { MessageBubblePreview(it, formatters, callbacks) }
    }

    val close = { onSheet(ConversationSheet.None) }
    AetherSheet(visible = sheet != ConversationSheet.None, onDismiss = close, detent = sheet.detent()) {
        when (sheet) {
            ConversationSheet.None -> Unit
            is ConversationSheet.ReactionPicker -> EmojiPicker(
                catalog = emojiCatalog,
                recents = state.recentEmoji,
                onPick = { emoji ->
                    vm.toggleReaction(sheet.message, emoji)
                    close()
                },
                onLongPick = vm::setQuickReaction,
                modifier = Modifier.testTag("reaction-picker"),
            )
            is ConversationSheet.Reactors -> {
                val reactors by remember(sheet) { vm.reactorsOf(sheet.message.id) }.collectAsState(persistentListOf())
                ReactorsContent(reactors) { emoji ->
                    vm.toggleReaction(sheet.message, emoji)
                    close()
                }
            }
            is ConversationSheet.Info -> {
                val receipts by remember(sheet) { vm.receiptsOf(sheet.message.id) }.collectAsState(persistentListOf())
                MessageInfoContent(receipts, formatters)
            }
            is ConversationSheet.EditHistory -> {
                val versions by remember(sheet) { vm.editHistory(sheet.message.id) }.collectAsState(persistentListOf())
                EditHistoryContent(sheet.message.body.orEmpty(), versions, formatters)
            }
            is ConversationSheet.Voters -> {
                val voters by remember(sheet) { vm.votersOf(sheet.message.id) }.collectAsState(persistentListOf())
                sheet.message.poll?.let { VotersContent(it, voters) }
            }
            is ConversationSheet.Remind -> ReminderContent(
                now = actions.now,
                onPreset = {
                    vm.remind(sheet.message, it)
                    close()
                },
                onCustom = {
                    vm.remindAt(sheet.message, it)
                    close()
                },
            )
            is ConversationSheet.Delete -> DeleteContent(
                canRevoke = sheet.canRevoke,
                onDeleteForMe = {
                    vm.deleteForMe(sheet.ids)
                    close()
                },
                onDeleteForEveryone = {
                    vm.revoke(sheet.ids)
                    close()
                },
            )
            ConversationSheet.SendOptions -> SendOptionsContent(
                onSilent = {
                    vm.send(silent = true)
                    close()
                },
                onSchedule = { onSheet(ConversationSheet.Schedule) },
                onViewOnce = {
                    vm.send(viewOnce = true)
                    close()
                },
            )
            ConversationSheet.Schedule -> {
                SheetTitle(stringResource(R.string.chat_schedule_send))
                DateTimePicker(stringResource(R.string.chat_scheduled_save), actions.now, onConfirm = { at ->
                    vm.send(scheduleAt = at)
                    close()
                })
            }
            ConversationSheet.Languages -> SpeechPacks()
            ConversationSheet.Nearby -> state.header?.let { chat ->
                chat.peerUserId?.let { peer -> NearbyPanel(chat.chatId, peer, chat.title) }
            }
            ConversationSheet.CheckIn -> CheckInChoices(state.header?.title.orEmpty()) { text ->
                if (state.composer.text.isEmpty() && state.composer.editing == null) vm.draftCheckIn(text)
                close()
            }
            ConversationSheet.Attach -> {
                AttachContent(
                    onCamera = {
                        close()
                        actions.onNavigate(AetherDestination.Camera(state.header?.chatId))
                    },
                    onPoll = { onSheet(ConversationSheet.Poll) },
                    onChecklist = { onSheet(ConversationSheet.Checklist) },
                    onLocation = {
                        close()
                        state.header?.chatId?.let { actions.onNavigate(AetherDestination.ShareLocation(it)) }
                    },
                    onContact = {
                        close()
                        state.header?.chatId?.let { actions.onNavigate(AetherDestination.ShareContact(it)) }
                    },
                    onEvent = {
                        close()
                        state.header?.chatId?.let { actions.onNavigate(AetherDestination.CreateEvent(it)) }
                    },
                    onGallery = {
                        close()
                        actions.onPickGallery()
                    },
                    canPoll = state.header?.isBroadcast != true,
                    onDocument = {
                        close()
                        actions.onPickDocument()
                    },
                    onCheckIn = if (state.composer.text.isEmpty() && state.composer.editing == null && state.header != null) {
                        { onSheet(ConversationSheet.CheckIn) }
                    } else {
                        null
                    },
                    onLanguages = { onSheet(ConversationSheet.Languages) },
                    onNearby = if (state.header?.peerUserId != null) ({ onSheet(ConversationSheet.Nearby) }) else null,
                )
            }
            ConversationSheet.Poll -> PollComposerContent { poll ->
                vm.sendContent(poll)
                close()
            }
            ConversationSheet.Checklist -> ChecklistComposerContent { checklist ->
                vm.sendContent(checklist)
                close()
            }
        }
    }
}

/** A chat whose authors are people you can also write to one to one (a channel's are not). */
private fun ConversationHeaderUi?.isMemberChat() = this != null && isGroup && !isChannel

private fun ConversationSheet.detent(): SheetDetent = when (this) {
    is ConversationSheet.ReactionPicker,
    ConversationSheet.Languages,
    ConversationSheet.Nearby,
    ConversationSheet.CheckIn,
    ConversationSheet.Poll,
    ConversationSheet.Checklist,
    ConversationSheet.Schedule,
    -> SheetDetent.Expanded
    else -> SheetDetent.Half
}

private const val JUMP_WAIT_MILLIS = 1_500L
private const val UNREAD_WAIT_MILLIS = 2_000L
private const val TOAST_MILLIS = 2_000L
private const val SHORT_ID = 8

/** Long enough for the glide of the other messages to come to rest. */
private const val GLIDE_MILLIS = 700L

/** "Save to contacts" for a shared card that is not an Aether account: the system editor, pre-filled. */
private fun saveContact(context: Context, contact: ContactUi) {
    val intent = Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
        .putExtra(ContactsContract.Intents.Insert.NAME, contact.displayName)
    contact.phoneNumbers.getOrNull(0)?.let { intent.putExtra(ContactsContract.Intents.Insert.PHONE, it) }
    contact.phoneNumbers.getOrNull(1)?.let { intent.putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE, it) }
    contact.phoneNumbers.getOrNull(2)?.let { intent.putExtra(ContactsContract.Intents.Insert.TERTIARY_PHONE, it) }
    runCatching { context.startActivity(intent) }.onFailure { if (it !is ActivityNotFoundException) throw it }
}
