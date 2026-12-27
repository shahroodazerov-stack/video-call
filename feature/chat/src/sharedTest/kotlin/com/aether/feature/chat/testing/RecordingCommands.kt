package com.aether.feature.chat.testing

import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.ReminderPreset
import com.aether.feature.chat.conversation.ConversationCommands
import com.aether.feature.chat.conversation.EditVersionUi
import com.aether.feature.chat.conversation.MentionUi
import com.aether.feature.chat.conversation.ReactorUi
import com.aether.feature.chat.conversation.ReceiptUi
import com.aether.feature.chat.conversation.VoterUi
import com.aether.feature.chat.model.MessageUiModel
import java.time.Instant
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Records every command the conversation screen issues (UI tests). */
class RecordingCommands : ConversationCommands {
    val calls = mutableListOf<Pair<String, List<Any?>>>()
    var reactors: ImmutableList<ReactorUi> = persistentListOf()
    var voters: ImmutableList<VoterUi> = persistentListOf()
    var history: ImmutableList<EditVersionUi> = persistentListOf()

    fun names(): List<String> = calls.map { it.first }

    fun args(name: String): List<Any?> = calls.last { it.first == name }.second

    private fun record(name: String, vararg args: Any?) {
        calls += name to args.toList()
    }

    override fun onTextChange(text: String) {
        record("onTextChange", text)
    }

    override fun send(silent: Boolean, scheduleAt: Instant?, viewOnce: Boolean) {
        record("send", silent, scheduleAt, viewOnce)
    }

    override fun sendContent(content: OutgoingContent, silent: Boolean, scheduleAt: Instant?) {
        record("sendContent", content, silent, scheduleAt)
    }

    override fun startReply(message: MessageUiModel) {
        record("startReply", message)
    }

    override fun cancelReply() {
        record("cancelReply")
    }

    override fun receiptsOf(messageId: String): Flow<ImmutableList<ReceiptUi>> = flowOf(persistentListOf())

    override fun pickMention(mention: MentionUi) {
        record("pickMention")
    }

    override fun replyPrivately(message: MessageUiModel) {
        record("replyPrivately")
    }

    override fun dismissLinkPreview() {
        record("dismissLinkPreview")
    }

    override fun startEdit(message: MessageUiModel) {
        record("startEdit", message)
    }

    override fun cancelEdit() {
        record("cancelEdit")
    }

    override fun onRecording(active: Boolean, video: Boolean) {
        record("onRecording", active, video)
    }

    override fun toggleReaction(message: MessageUiModel, emoji: String) {
        record("toggleReaction", message, emoji)
    }

    override fun quickReact(message: MessageUiModel) {
        record("quickReact", message)
    }

    override fun setQuickReaction(emoji: String) {
        record("setQuickReaction", emoji)
    }

    override fun insertEmoji(glyph: String) {
        record("insertEmoji", glyph)
    }

    override fun loadEmojiCatalog() {
        record("loadEmojiCatalog")
    }

    override fun reactorsOf(messageId: String): Flow<ImmutableList<ReactorUi>> = flowOf(reactors).also { record("reactorsOf", messageId) }
    override fun votersOf(messageId: String): Flow<ImmutableList<VoterUi>> = flowOf(voters).also { record("votersOf", messageId) }
    override fun editHistory(messageId: String): Flow<ImmutableList<EditVersionUi>> = flowOf(history).also { record(
        "editHistory",
        messageId,
    ) }
    override fun setStarred(ids: Collection<String>, starred: Boolean) {
        record("setStarred", ids, starred)
    }

    override fun pin(message: MessageUiModel, pinned: Boolean) {
        record("pin", message, pinned)
    }

    override fun unpin(messageId: String) {
        record("unpin", messageId)
    }

    override fun revoke(ids: Collection<String>) {
        record("revoke", ids)
    }

    override fun deleteForMe(ids: Collection<String>) {
        record("deleteForMe", ids)
    }

    override fun retry(message: MessageUiModel) {
        record("retry", message)
    }

    override fun remind(message: MessageUiModel, preset: ReminderPreset) {
        record("remind", message, preset)
    }

    override fun remindAt(message: MessageUiModel, at: Instant) {
        record("remindAt", message, at)
    }

    override fun vote(message: MessageUiModel, options: Set<Int>) {
        record("vote", message, options)
    }

    override fun closePoll(message: MessageUiModel) {
        record("closePoll", message)
    }

    override fun addChecklistItem(message: MessageUiModel, text: String) {
        record("addChecklistItem", message, text)
    }

    override fun toggleChecklistItem(message: MessageUiModel, itemId: String, checked: Boolean) {
        record("toggleChecklistItem", message, itemId, checked)
    }

    override fun removeChecklistItem(message: MessageUiModel, itemId: String) {
        record("removeChecklistItem", message, itemId)
    }

    override fun openViewOnce(message: MessageUiModel) {
        record("openViewOnce", message)
    }

    override fun closeViewOnce() {
        record("closeViewOnce")
    }

    override fun toggleSelection(id: String) {
        record("toggleSelection", id)
    }

    override fun clearSelection() {
        record("clearSelection")
    }

    override fun forward(ids: Collection<String>) {
        record("forward", ids)
    }

    override fun copySelected(items: List<MessageUiModel>) {
        record("copySelected", items)
    }

    override fun shareSelected(items: List<MessageUiModel>) {
        record("shareSelected", items)
    }

    override fun starSelected(items: List<MessageUiModel>) {
        record("starSelected", items)
    }

    override fun onJumpTo(messageId: String) {
        record("onJumpTo", messageId)
    }

    override fun loadAround(messageId: String) {
        record("loadAround", messageId)
    }

    override fun resetAnchor() {
        record("resetAnchor")
    }

    override fun onReadUpTo(newest: MessageUiModel?, visibleIncoming: List<MessageUiModel>) {
        record("onReadUpTo", newest, visibleIncoming)
    }

    override fun openInfo() {
        record("openInfo")
    }

    override fun openSafetyNumber() {
        record("openSafetyNumber")
    }

    override fun acceptNewSafetyNumber() {
        record("acceptNewSafetyNumber")
    }

    override fun unblockPeer() {
        record("unblockPeer")
    }

    override fun acceptRequest() {
        record("acceptRequest")
    }

    override fun declineRequest(block: Boolean) {
        record("declineRequest:$block")
    }

    override fun startCall(video: Boolean) {
        record("startCall", video)
    }

    override fun openScheduled() {
        record("openScheduled")
    }

    override fun openThread(message: MessageUiModel) {
        record("openThread", message)
    }

    override fun openMedia(message: MessageUiModel, index: Int) {
        record("openMedia", message)
    }
}
