package com.aether.feature.groups.testing

import android.net.Uri
import com.aether.core.database.model.GroupRole
import com.aether.core.sync.chat.MuteDuration
import com.aether.core.sync.export.ExportFormat
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.SlowMode
import com.aether.core.sync.location.LiveDuration
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.channel.ChannelActions
import com.aether.feature.groups.community.CommunityActions
import com.aether.feature.groups.community.CreateCommunityActions
import com.aether.feature.groups.create.ContactUi
import com.aether.feature.groups.create.CreateGroupActions
import com.aether.feature.groups.export.ChatExportActions
import com.aether.feature.groups.info.GroupInfoActions
import com.aether.feature.groups.info.GroupInfoNavigation
import com.aether.feature.groups.info.MemberUi
import com.aether.feature.groups.invite.GroupInviteActions
import com.aether.feature.groups.location.ShareLocationActions
import com.aether.feature.groups.mute.ChatMuteActions
import com.aether.feature.groups.permissions.GroupPermissionsActions
import com.aether.feature.groups.share.CreateEventActions
import com.aether.feature.groups.share.EventActions
import com.aether.feature.groups.share.EventLength
import com.aether.feature.groups.share.ShareContactActions
import com.aether.feature.groups.share.ShareableContact
import java.time.LocalDate
import java.time.LocalTime

/** Records every call as a readable string ("toggle:<id>") so tests can assert interaction order. */
open class Recorder {
    val calls = mutableListOf<String>()

    protected fun record(call: String) {
        calls += call
    }
}

class RecordingCreateActions : Recorder(), CreateGroupActions {
    override fun onBack() = record("back")

    override fun onQueryChange(query: String) = record("query:$query")

    override fun onToggle(contact: ContactUi) = record("toggle:${contact.userId}")

    override fun onNext() = record("next")

    override fun onNameChange(name: String) = record("name:$name")

    override fun onDescriptionChange(text: String) = record("description:$text")

    override fun onPickIcon() = record("pickIcon")

    override fun onRemoveIcon() = record("removeIcon")

    override fun onCreate() = record("create")
}

class RecordingInfoActions : Recorder(), GroupInfoActions {
    override fun onMemberClick(member: MemberUi) = record("member:${member.userId}")

    override fun onDismissMember() = record("dismissMember")

    override fun onMessageMember(member: MemberUi) = record("message:${member.userId}")

    override fun onSetRole(member: MemberUi, role: GroupRole) = record("role:${member.userId}:$role")

    override fun onRemoveMember(member: MemberUi) = record("remove:${member.userId}")

    override fun onSaveInfo(name: String, description: String) = record("save:$name")

    override fun onAddMembers(userIds: List<String>) = record("add:${userIds.joinToString()}")

    override fun onLeave() = record("leave")
}

fun recordingNavigation(log: MutableList<String>) = GroupInfoNavigation(
    onBack = { log += "back" },
    onOpenChat = { log += "chat:$it" },
    onLeft = { log += "left" },
    onPermissions = { log += "permissions" },
    onInvite = { log += "invite" },
    onCommunity = { log += "community:$it" },
    onReport = { log += "report:$it" },
)

class RecordingPermissionsActions : GroupPermissionsActions {
    val calls = mutableListOf<String>()

    override fun onToggle(action: GroupAction, enabled: Boolean) {
        calls += "toggle:${action.name}:$enabled"
    }

    override fun onSlowMode(mode: SlowMode) {
        calls += "slow:${mode.name}"
    }

    override fun onJoinApproval(enabled: Boolean) {
        calls += "approval:$enabled"
    }
}

class RecordingInviteActions : GroupInviteActions {
    val calls = mutableListOf<String>()

    override fun onResetLink() {
        calls += "reset"
    }

    override fun onRevokeLink() {
        calls += "revoke"
    }

    override fun onApprove(userId: String) {
        calls += "approve:$userId"
    }

    override fun onDecline(userId: String) {
        calls += "decline:$userId"
    }
}

class RecordingCommunityActions : CommunityActions, CreateCommunityActions {
    val calls = mutableListOf<String>()

    override fun onAddTopic(name: String) {
        calls += "topic:$name"
    }

    override fun onAddMembers(userIds: List<String>) {
        calls += "add:${userIds.joinToString()}"
    }

    override fun onLeave() {
        calls += "leave"
    }

    override fun onName(value: String) {
        calls += "name:$value"
    }

    override fun onDescription(value: String) {
        calls += "description:$value"
    }

    override fun onToggleMember(userId: String) {
        calls += "member:$userId"
    }

    override fun onToggleTopic(topic: String) {
        calls += "chip:$topic"
    }

    override fun onCreate() {
        calls += "create"
    }
}

class RecordingChannelActions : ChannelActions {
    val calls = mutableListOf<String>()

    override fun onSubscribe() {
        calls += "subscribe"
    }

    override fun onUnsubscribe() {
        calls += "unsubscribe"
    }

    override fun onDraft(text: String) {
        calls += "draft:$text"
    }

    override fun onPublish() {
        calls += "publish"
    }

    override fun onReact(postId: String, emoji: String) {
        calls += "react:$postId:$emoji"
    }

    override fun onOpenChat(postId: String?) {
        calls += "open:$postId"
    }

    override fun onComments(postId: String) {
        calls += "comments:$postId"
    }
}

class RecordingLocationActions : ShareLocationActions {
    val calls = mutableListOf<String>()

    override fun onPermissionResult(granted: Boolean) {
        calls += "permission:$granted"
    }

    override fun onRefresh() {
        calls += "refresh"
    }

    override fun onLabel(value: String) {
        calls += "label:$value"
    }

    override fun onDuration(duration: LiveDuration) {
        calls += "duration:${duration.name}"
    }

    override fun onSendPin() {
        calls += "pin"
    }

    override fun onStartLive() {
        calls += "live"
    }

    override fun onStopLive() {
        calls += "stop"
    }
}

class RecordingShareActions : ShareContactActions, CreateEventActions, EventActions {
    val calls = mutableListOf<String>()

    override fun onQuery(value: String) {
        calls += "query:$value"
    }

    override fun onShareAether(contact: ShareableContact) {
        calls += "aether:${contact.userId}"
    }

    override fun onPhoneContactPicked(uri: Uri?) {
        calls += "picked:$uri"
    }

    override fun onSendPicked() {
        calls += "sendPicked"
    }

    override fun onClearPicked() {
        calls += "clearPicked"
    }

    override fun onTitle(value: String) {
        calls += "title:$value"
    }

    override fun onDate(date: LocalDate) {
        calls += "date:$date"
    }

    override fun onTime(time: LocalTime) {
        calls += "time:$time"
    }

    override fun onLength(length: EventLength) {
        calls += "length:${length.name}"
    }

    override fun onLocation(value: String) {
        calls += "location:$value"
    }

    override fun onNotes(value: String) {
        calls += "notes:$value"
    }

    override fun onSend() {
        calls += "send"
    }

    override fun onRespond(response: RsvpResponse) {
        calls += "rsvp:${response.name}"
    }
}

class RecordingMuteActions : ChatMuteActions {
    val calls = mutableListOf<String>()

    override fun onUnmute() {
        calls += "unmute"
    }

    override fun onMute(duration: MuteDuration) {
        calls += "mute:${duration.name}"
    }

    override fun onMentionOverride(enabled: Boolean) {
        calls += "mentions:$enabled"
    }
}

class RecordingExportActions : ChatExportActions {
    val calls = mutableListOf<String>()

    override fun onFormat(format: ExportFormat) {
        calls += "format:${format.name}"
    }

    override fun onIncludeMedia(enabled: Boolean) {
        calls += "media:$enabled"
    }

    override fun onExport() {
        calls += "export"
    }
}
