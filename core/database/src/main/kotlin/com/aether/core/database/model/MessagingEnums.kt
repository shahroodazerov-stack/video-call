package com.aether.core.database.model

import com.aether.core.database.converter.CodedEnum

/** Kind of conversation a chat row represents. */
enum class ChatType(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    DIRECT(1),
    GROUP(2),
    CHANNEL(3),
    COMMUNITY_ANNOUNCEMENTS(4),
    NOTE_TO_SELF(5),

    /** Exists only on this device: what is written here goes to every member as an ordinary 1:1 message. */
    BROADCAST(6),
}

/** Content type of a message bubble. */
enum class MessageType(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    TEXT(1),
    IMAGE(2),
    VIDEO(3),
    VOICE_NOTE(4),
    VIDEO_CIRCLE(5),
    DOCUMENT(6),
    STICKER(7),
    GIF(8),
    LOCATION(9),
    LIVE_LOCATION(10),
    CONTACT_CARD(11),
    POLL(12),
    CHECKLIST(13),
    CALL_EVENT(14),
    SYSTEM(15),
    ALBUM(16),
    CALENDAR_EVENT(17),
    STORY_REPLY(18),
}

/**
 * Delivery lifecycle. Outgoing: SCHEDULED → QUEUED → SENDING → SENT → DELIVERED → READ (→ PLAYED for voice/video
 * notes), or FAILED. Incoming messages are RECEIVED.
 */
/** The event a `SYSTEM` message row records (the chat timeline's centred notices). */
enum class SystemEvent(override val code: Int) : CodedEnum {
    NONE(0),
    /** The chat's disappearing-message timer changed; `system_value` is the new timer (`null` = off). */
    DISAPPEARING_TIMER(1),

    /** The local user created the group. */
    GROUP_CREATED(2),

    /** The actor added the members listed in `system_args` (comma-separated user ids), or approved their requests. */
    MEMBERS_ADDED(3),

    /** The actor removed the members listed in `system_args`. */
    MEMBERS_REMOVED(4),

    /** The actor left the group. */
    MEMBER_LEFT(5),

    /** The actor gave the member in `system_args` the role whose `GroupRole` code is `system_value`. */
    ROLE_CHANGED(6),

    /** The actor renamed the group to `system_args`. */
    GROUP_RENAMED(7),

    /** The actor changed (or removed) the group icon. */
    GROUP_ICON_CHANGED(8),

    /** The actor changed the group description. */
    GROUP_DESCRIPTION_CHANGED(9),

    /**
     * The peer's identity key changed (a new safety number). `system_args` is the new key (base64), so the same
     * change seen from several of the peer's devices is recorded once; `system_value` is 1 when the old key had been
     * verified.
     */
    SECURITY_CODE_CHANGED(10),

    /**
     * The local user marked the peer's safety number as verified (`system_value` 1) or not verified (0). The row's
     * sender is the peer it concerns; it is outgoing because the local user made the change.
     */
    IDENTITY_VERIFIED(11),

    /**
     * A message from the row's sender could not be decrypted and was asked for again. The message takes this row's
     * place once it arrives.
     */
    MESSAGE_PENDING(12),
}

enum class MessageStatus(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    QUEUED(1),
    SENDING(2),
    SENT(3),
    DELIVERED(4),
    READ(5),
    PLAYED(6),
    FAILED(7),
    SCHEDULED(8),
    RECEIVED(9),
}

enum class AttachmentKind(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    IMAGE(1),
    VIDEO(2),
    VOICE_NOTE(3),
    VIDEO_CIRCLE(4),
    AUDIO(5),
    DOCUMENT(6),
    STICKER(7),
    GIF(8),
}

/** State of a 64KB-chunked resumable E2EE media transfer. */
enum class TransferState(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    PENDING_UPLOAD(1),
    UPLOADING(2),
    UPLOADED(3),
    REMOTE(4),
    DOWNLOADING(5),
    DOWNLOADED(6),
    FAILED(7),
    CANCELLED(8),
    EXPIRED(9),
}

/** Operation carried by an outbox entry (Phase 068). */
enum class OutboxKind(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    MESSAGE(1),
    REACTION(2),
    EDIT(3),
    REVOKE(4),
    POLL_VOTE(5),
    READ_RECEIPT(6),
    DELIVERY_RECEIPT(7),
    CHECKLIST_OP(8),
    PIN(9),
    GROUP_EVENT(10),
    STORY(11),
    STORY_VIEW(12),
    SELF_SYNC(13),
    MEDIA_UPLOAD(14),
    CALL_SIGNAL(15),
    DISAPPEARING_TIMER(16),

    /** Our own profile card (name, about, photo) for contacts and our other devices. */
    PROFILE(17),

    /** A message sent again to one device that could not decrypt it. */
    RESEND(18),
}

/**
 * Wire priority lane (Phase 067). The code is the lane number, so `ORDER BY priority ASC` drains P0 first.
 */
enum class OutboxPriority(override val code: Int) : CodedEnum {
    P0_CALL_SIGNALING(0),
    P1_TEXT_MESSAGES(1),
    P2_RECEIPTS_AND_PRESENCE(2),
    P3_MEDIA_AND_BACKUP(3),
}

enum class OutboxState(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    PENDING(1),
    IN_FLIGHT(2),
    SENT(3),
    FAILED_RETRYABLE(4),
    FAILED_PERMANENT(5),
}

enum class DevicePlatform(override val code: Int) : CodedEnum {
    UNKNOWN(0),
    ANDROID(1),
    IOS(2),
    DESKTOP(3),
    WEB(4),
    WEAR(5),
}
