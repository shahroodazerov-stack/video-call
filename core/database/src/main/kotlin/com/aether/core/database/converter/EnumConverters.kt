package com.aether.core.database.converter

import androidx.room.TypeConverter
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.BandwidthCategory
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.database.model.ChannelRole
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.ChunkState
import com.aether.core.database.model.DevicePlatform
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.NetworkClass
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.OutboxState
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.model.StoryMediaType
import com.aether.core.database.model.SystemEvent
import com.aether.core.database.model.TransferState

/** Enum ⇄ stable integer code converters for every persisted enum. */
object EnumConverters {
    private val chatType = EnumCodec(ChatType.entries, ChatType.UNKNOWN)
    private val messageType = EnumCodec(MessageType.entries, MessageType.UNKNOWN)
    private val messageStatus = EnumCodec(MessageStatus.entries, MessageStatus.UNKNOWN)
    private val attachmentKind = EnumCodec(AttachmentKind.entries, AttachmentKind.UNKNOWN)
    private val transferState = EnumCodec(TransferState.entries, TransferState.UNKNOWN)
    private val outboxKind = EnumCodec(OutboxKind.entries, OutboxKind.UNKNOWN)
    private val outboxPriority = EnumCodec(OutboxPriority.entries, OutboxPriority.P3_MEDIA_AND_BACKUP)
    private val outboxState = EnumCodec(OutboxState.entries, OutboxState.UNKNOWN)
    private val devicePlatform = EnumCodec(DevicePlatform.entries, DevicePlatform.UNKNOWN)
    private val groupRole = EnumCodec(GroupRole.entries, GroupRole.UNKNOWN)
    private val memberStatus = EnumCodec(MemberStatus.entries, MemberStatus.UNKNOWN)
    private val channelRole = EnumCodec(ChannelRole.entries, ChannelRole.UNKNOWN)
    private val callDirection = EnumCodec(CallDirection.entries, CallDirection.UNKNOWN)
    private val callType = EnumCodec(CallType.entries, CallType.UNKNOWN)
    private val callOutcome = EnumCodec(CallOutcome.entries, CallOutcome.UNKNOWN)
    private val storyMediaType = EnumCodec(StoryMediaType.entries, StoryMediaType.UNKNOWN)
    private val storyAudience = EnumCodec(StoryAudience.entries, StoryAudience.UNKNOWN)
    private val audienceListType = EnumCodec(AudienceListType.entries, AudienceListType.UNKNOWN)
    private val chunkState = EnumCodec(ChunkState.entries, ChunkState.UNKNOWN)
    private val bandwidthCategory = EnumCodec(BandwidthCategory.entries, BandwidthCategory.UNKNOWN)
    private val networkClass = EnumCodec(NetworkClass.entries, NetworkClass.UNKNOWN)
    private val systemEvent = EnumCodec(SystemEvent.entries, SystemEvent.NONE)

    @TypeConverter @JvmStatic fun fromSystemEvent(v: SystemEvent): Int = v.code

    @TypeConverter @JvmStatic fun toSystemEvent(v: Int): SystemEvent = systemEvent.decode(v)

    @TypeConverter @JvmStatic fun fromChatType(v: ChatType): Int = v.code

    @TypeConverter @JvmStatic fun toChatType(v: Int): ChatType = chatType.decode(v)

    @TypeConverter @JvmStatic fun fromMessageType(v: MessageType): Int = v.code

    @TypeConverter @JvmStatic fun toMessageType(v: Int): MessageType = messageType.decode(v)

    @TypeConverter @JvmStatic fun fromMessageStatus(v: MessageStatus): Int = v.code

    @TypeConverter @JvmStatic fun toMessageStatus(v: Int): MessageStatus = messageStatus.decode(v)

    @TypeConverter @JvmStatic fun fromAttachmentKind(v: AttachmentKind): Int = v.code

    @TypeConverter @JvmStatic fun toAttachmentKind(v: Int): AttachmentKind = attachmentKind.decode(v)

    @TypeConverter @JvmStatic fun fromTransferState(v: TransferState): Int = v.code

    @TypeConverter @JvmStatic fun toTransferState(v: Int): TransferState = transferState.decode(v)

    @TypeConverter @JvmStatic fun fromOutboxKind(v: OutboxKind): Int = v.code

    @TypeConverter @JvmStatic fun toOutboxKind(v: Int): OutboxKind = outboxKind.decode(v)

    @TypeConverter @JvmStatic fun fromOutboxPriority(v: OutboxPriority): Int = v.code

    @TypeConverter @JvmStatic fun toOutboxPriority(v: Int): OutboxPriority = outboxPriority.decode(v)

    @TypeConverter @JvmStatic fun fromOutboxState(v: OutboxState): Int = v.code

    @TypeConverter @JvmStatic fun toOutboxState(v: Int): OutboxState = outboxState.decode(v)

    @TypeConverter @JvmStatic fun fromDevicePlatform(v: DevicePlatform): Int = v.code

    @TypeConverter @JvmStatic fun toDevicePlatform(v: Int): DevicePlatform = devicePlatform.decode(v)

    @TypeConverter @JvmStatic fun fromGroupRole(v: GroupRole): Int = v.code

    @TypeConverter @JvmStatic fun toGroupRole(v: Int): GroupRole = groupRole.decode(v)

    @TypeConverter @JvmStatic fun fromMemberStatus(v: MemberStatus): Int = v.code

    @TypeConverter @JvmStatic fun toMemberStatus(v: Int): MemberStatus = memberStatus.decode(v)

    @TypeConverter @JvmStatic fun fromChannelRole(v: ChannelRole): Int = v.code

    @TypeConverter @JvmStatic fun toChannelRole(v: Int): ChannelRole = channelRole.decode(v)

    @TypeConverter @JvmStatic fun fromCallDirection(v: CallDirection): Int = v.code

    @TypeConverter @JvmStatic fun toCallDirection(v: Int): CallDirection = callDirection.decode(v)

    @TypeConverter @JvmStatic fun fromCallType(v: CallType): Int = v.code

    @TypeConverter @JvmStatic fun toCallType(v: Int): CallType = callType.decode(v)

    @TypeConverter @JvmStatic fun fromCallOutcome(v: CallOutcome): Int = v.code

    @TypeConverter @JvmStatic fun toCallOutcome(v: Int): CallOutcome = callOutcome.decode(v)

    @TypeConverter @JvmStatic fun fromStoryMediaType(v: StoryMediaType): Int = v.code

    @TypeConverter @JvmStatic fun toStoryMediaType(v: Int): StoryMediaType = storyMediaType.decode(v)

    @TypeConverter @JvmStatic fun fromStoryAudience(v: StoryAudience): Int = v.code

    @TypeConverter @JvmStatic fun toStoryAudience(v: Int): StoryAudience = storyAudience.decode(v)

    @TypeConverter @JvmStatic fun fromAudienceListType(v: AudienceListType): Int = v.code

    @TypeConverter @JvmStatic fun toAudienceListType(v: Int): AudienceListType = audienceListType.decode(v)

    @TypeConverter @JvmStatic fun fromChunkState(v: ChunkState): Int = v.code

    @TypeConverter @JvmStatic fun toChunkState(v: Int): ChunkState = chunkState.decode(v)

    @TypeConverter @JvmStatic fun fromBandwidthCategory(v: BandwidthCategory): Int = v.code

    @TypeConverter @JvmStatic fun toBandwidthCategory(v: Int): BandwidthCategory = bandwidthCategory.decode(v)

    @TypeConverter @JvmStatic fun fromNetworkClass(v: NetworkClass): Int = v.code

    @TypeConverter @JvmStatic fun toNetworkClass(v: Int): NetworkClass = networkClass.decode(v)
}
