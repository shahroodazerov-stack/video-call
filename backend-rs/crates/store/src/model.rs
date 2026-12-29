//! Domain types, mirroring `internal/store/store.go` with Rust naming.
//!
//! Conventions: times are `i64` Unix **milliseconds** and `0` means "unset" (SQL NULL / Go zero time). Byte fields
//! are `Vec<u8>`; `Option<Vec<u8>>` is used where the Go code distinguishes a nil slice (absent) from a present
//! value. A zero [`Ulid`] means "no user" where Go stores SQL NULL.

use aether_core::Ulid;
use bytes::Bytes;

/// The primary device plus five companions.
pub const MAX_DEVICES: u8 = 6;

/// The device id of the registering (primary) device.
pub const PRIMARY_DEVICE: u8 = 1;

/// Mailbox retention applied when an envelope carries no expiry (`interval '30 days'`), in milliseconds.
pub const MAILBOX_RETENTION_MS: i64 = 30 * 24 * 60 * 60 * 1000;

/// Input bounds. Values marked "PG" are PostgreSQL CHECK constraints of the Go schema; the others bound columns
/// PostgreSQL leaves unlimited, chosen well above anything the services accept.
pub mod limits {
    /// PG: `octet_length(phone_hash) = 32`, also verification `phone_hash`/`code_hash`.
    pub const HASH_BYTES: usize = 32;
    /// PG: `octet_length(registration_lock) = 32`.
    pub const REGISTRATION_LOCK_BYTES: usize = 32;
    /// PG: identity `public_key`, device `auth_key`, agreement key, one-time and signed prekey publics.
    pub const KEY_BYTES: usize = 32;
    /// PG: Ed25519 signatures (`agreement_signature`, prekey signatures).
    pub const SIGNATURE_BYTES: usize = 64;
    /// PG: ML-KEM-768 public key of a PQ prekey.
    pub const PQ_KEY_BYTES: usize = 1184;
    /// PG: challenge nonce.
    pub const NONCE_BYTES: usize = 32;
    /// PG: `account_passkeys.credential_id` 1..=1023 (also applied to the registration passkey on `users`).
    pub const MAX_CREDENTIAL_ID: usize = 1023;
    /// Passkey public keys (PKIX DER; PG unbounded).
    pub const MAX_PUBLIC_KEY: usize = 4096;
    /// Encrypted device names (PG unbounded; the auth service accepts at most 512).
    pub const MAX_DEVICE_NAME: usize = 4096;
    /// PG: `octet_length(push_address) <= 2048`.
    pub const MAX_PUSH_ADDRESS: usize = 2048;
    /// Verification-session discovery tag (PG unbounded; the directory service uses 32).
    pub const MAX_DISCOVERY_TAG: usize = 256;
    /// PG: `discovery_entries.tag` length.
    pub const DISCOVERY_TAG_BYTES: usize = 32;
    /// PG: `discovery_entries.bucket BETWEEN 0 AND 65535`.
    pub const MAX_DISCOVERY_BUCKET: i32 = 65_535;
    /// PG: provisioning envelope id length.
    pub const PROVISIONING_ID_BYTES: usize = 16;
    /// PG: `length(envelope) <= 16384`.
    pub const MAX_PROVISIONING_ENVELOPE: usize = 16_384;
    /// PG: history `transfer_id` length.
    pub const TRANSFER_ID_BYTES: usize = 16;
    /// PG: history `idx BETWEEN -1 AND 4095`.
    pub const MIN_HISTORY_INDEX: i32 = -1;
    /// PG: history `idx BETWEEN -1 AND 4095`.
    pub const MAX_HISTORY_INDEX: i32 = 4095;
    /// PG: `length(data) <= 1048576`.
    pub const MAX_HISTORY_CHUNK: usize = 1 << 20;
    /// Mailbox envelope payload (PG unbounded; the relay caps ciphertext at 192 KiB).
    pub const MAX_ENVELOPE_PAYLOAD: usize = 1 << 20;
    /// PG: `media_objects.chunk_size = 65536`, `media_chunks.size BETWEEN 1 AND 65536`.
    pub const MEDIA_CHUNK_SIZE: i32 = 65_536;
    /// Media chunk object key (PG `text`, unbounded).
    pub const MAX_OBJECT_KEY: usize = 1024;
    /// PG `integer` key ids: the largest prekey id the schema can hold.
    pub const MAX_KEY_ID: u32 = i32::MAX as u32;
    /// PG `integer CHECK (registration_id > 0)`: the largest registration id.
    pub const MAX_REGISTRATION_ID: u32 = i32::MAX as u32;
}

/// An account.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct User {
    pub id: Ulid,
    /// HMAC-SHA256 of the E.164 number (32 bytes); `None` for passkey-only accounts.
    pub phone_hash: Option<Vec<u8>>,
    /// The registration passkey's credential id (unique across accounts).
    pub passkey_credential_id: Option<Vec<u8>>,
    /// The registration passkey's public key (PKIX DER).
    pub passkey_public_key: Option<Vec<u8>>,
    pub passkey_sign_count: u32,
    /// SHA-256 of the Two-Step Verification token (32 bytes); `None` without a lock. `register` preserves it.
    pub registration_lock: Option<Vec<u8>>,
    /// Creation time (store clock); ignored on input.
    pub created_at: i64,
}

/// A WebAuthn credential added to an existing account (beyond the registration passkey on [`User`]).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct AccountPasskey {
    pub user_id: Ulid,
    pub credential_id: Vec<u8>,
    /// PKIX DER.
    pub public_key: Vec<u8>,
    pub sign_count: u32,
    /// `0` on input means "now".
    pub created_at: i64,
    /// Last successful assertion; `0` when never used.
    pub last_used_at: i64,
}

/// A push transport.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PushKind {
    Fcm,
    UnifiedPush,
}

impl PushKind {
    /// The wire / database name (`"fcm"`, `"unifiedpush"`).
    pub fn as_str(self) -> &'static str {
        match self {
            PushKind::Fcm => "fcm",
            PushKind::UnifiedPush => "unifiedpush",
        }
    }

    /// Parses the exact wire name.
    pub fn parse(s: &str) -> Option<PushKind> {
        match s {
            "fcm" => Some(PushKind::Fcm),
            "unifiedpush" => Some(PushKind::UnifiedPush),
            _ => None,
        }
    }

    pub(crate) fn code(self) -> u8 {
        match self {
            PushKind::Fcm => 1,
            PushKind::UnifiedPush => 2,
        }
    }

    pub(crate) fn from_code(c: u8) -> Option<PushKind> {
        match c {
            1 => Some(PushKind::Fcm),
            2 => Some(PushKind::UnifiedPush),
            _ => None,
        }
    }
}

/// An FCM registration token or a UnifiedPush endpoint URL (pushes never carry content).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PushEndpoint {
    pub kind: PushKind,
    pub address: String,
}

/// A registered device of an account.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Device {
    pub user_id: Ulid,
    /// 1..=6; ignored on input by `register` (always 1) and `add_device` (lowest free id).
    pub device_id: u8,
    /// Ed25519 public key (32 bytes).
    pub auth_key: Vec<u8>,
    /// 1..=2^31-1.
    pub registration_id: u32,
    /// Opaque, client-encrypted name; empty when none.
    pub encrypted_name: Vec<u8>,
    pub created_at: i64,
    pub last_seen_at: i64,
    /// The wake-up address; `None` when the device relies on its persistent connection.
    pub push: Option<PushEndpoint>,
}

/// A phone-number verification (OTP) session.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct VerificationSession {
    pub id: Ulid,
    pub phone_hash: Vec<u8>,
    pub code_hash: Vec<u8>,
    /// PG `smallint`.
    pub attempts: i32,
    pub expires_at: i64,
    /// The number's contact-discovery bucket, published on successful registration (0 when unused).
    pub discovery_bucket: i32,
    /// The number's discovery tag; `None` when discovery is disabled.
    pub discovery_tag: Option<Vec<u8>>,
}

/// What a single-use challenge authorises.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ChallengePurpose {
    /// Device authentication (`"device"`).
    Device,
    /// Passkey registration / assertion (`"passkey"`).
    Passkey,
    /// Adding a passkey to the authenticated account (`"passkey-add"`).
    PasskeyAdd,
    /// A one-time device-link code minted by the primary (`"link"`).
    Link,
    /// The primary device's signed account deletion (`"account-delete"`).
    AccountDelete,
    /// Phone-less anonymous registration protected by Hashcash PoW (`"anon-register"`).
    AnonymousRegister,
}

impl ChallengePurpose {
    /// The exact database string.
    pub fn as_str(self) -> &'static str {
        match self {
            ChallengePurpose::Device => "device",
            ChallengePurpose::Passkey => "passkey",
            ChallengePurpose::PasskeyAdd => "passkey-add",
            ChallengePurpose::Link => "link",
            ChallengePurpose::AccountDelete => "account-delete",
            ChallengePurpose::AnonymousRegister => "anon-register",
        }
    }

    /// Parses the exact database string.
    pub fn parse(s: &str) -> Option<ChallengePurpose> {
        match s {
            "device" => Some(ChallengePurpose::Device),
            "passkey" => Some(ChallengePurpose::Passkey),
            "passkey-add" => Some(ChallengePurpose::PasskeyAdd),
            "link" => Some(ChallengePurpose::Link),
            "account-delete" => Some(ChallengePurpose::AccountDelete),
            "anon-register" => Some(ChallengePurpose::AnonymousRegister),
            _ => None,
        }
    }

    pub(crate) fn code(self) -> u8 {
        match self {
            ChallengePurpose::Device => 1,
            ChallengePurpose::Passkey => 2,
            ChallengePurpose::PasskeyAdd => 3,
            ChallengePurpose::Link => 4,
            ChallengePurpose::AccountDelete => 5,
            ChallengePurpose::AnonymousRegister => 6,
        }
    }

    pub(crate) fn from_code(c: u8) -> Option<ChallengePurpose> {
        match c {
            1 => Some(ChallengePurpose::Device),
            2 => Some(ChallengePurpose::Passkey),
            3 => Some(ChallengePurpose::PasskeyAdd),
            4 => Some(ChallengePurpose::Link),
            5 => Some(ChallengePurpose::AccountDelete),
            6 => Some(ChallengePurpose::AnonymousRegister),
            _ => None,
        }
    }
}

/// A single-use nonce.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Challenge {
    /// 32 bytes.
    pub nonce: Vec<u8>,
    pub purpose: ChallengePurpose,
    /// The authenticating user (device), the pre-allocated id (passkey registration), …; zero = none.
    pub user_id: Ulid,
    /// `0` = none.
    pub device_id: u8,
    pub expires_at: i64,
}

/// The X25519 half of a client identity, bound to the Ed25519 identity key by
/// `signature = Ed25519(identity, 0x05 || key)` (verified by the auth service, not the store).
/// Both fields empty means "no agreement key" (SQL NULL).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct IdentityAgreement {
    /// 32 bytes.
    pub key: Vec<u8>,
    /// 64 bytes.
    pub signature: Vec<u8>,
}

/// A (re-)registration of an account's primary device.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Registration {
    pub user: User,
    /// Ed25519 identity key (32 bytes).
    pub identity_key: Vec<u8>,
    /// Replaces (or with `None` clears) the account's agreement key.
    pub identity_agreement: Option<IdentityAgreement>,
    /// The primary device (`device_id` ignored: always 1).
    pub primary: Device,
}

/// Where an account deletion was requested.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum DeletionChannel {
    /// The primary device signed a fresh deletion challenge.
    InApp = 1,
    /// The phone number was re-verified on the web deletion page.
    OnWeb = 2,
}

impl DeletionChannel {
    /// The stored code (1 or 2).
    pub fn as_u8(self) -> u8 {
        self as u8
    }

    /// Parses the stored code.
    pub fn from_u8(v: u8) -> Option<DeletionChannel> {
        match v {
            1 => Some(DeletionChannel::InApp),
            2 => Some(DeletionChannel::OnWeb),
            _ => None,
        }
    }
}

/// The audit record kept after an account is deleted.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AccountDeletion {
    pub user_id: Ulid,
    pub channel: DeletionChannel,
    pub deleted_at: i64,
}

/// A signed (classical) prekey.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SignedPreKey {
    /// 0..=2^31-1.
    pub key_id: u32,
    /// 32 bytes.
    pub public_key: Vec<u8>,
    /// 64 bytes.
    pub signature: Vec<u8>,
}

/// A one-time (classical) prekey.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct OneTimePreKey {
    /// 0..=2^31-1.
    pub key_id: u32,
    /// 32 bytes.
    pub public_key: Vec<u8>,
}

/// An ML-KEM-768 prekey (one-time, or the device's last-resort key).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PqPreKey {
    /// 0..=2^31-1; shares one id space with the last-resort key of the device.
    pub key_id: u32,
    /// 1184 bytes.
    pub public_key: Vec<u8>,
    /// 64 bytes.
    pub signature: Vec<u8>,
    pub last_resort: bool,
}

/// One prekey upload: replaces the signed prekey / last-resort key (when set) and adds one-time keys.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PreKeyUpload {
    pub signed_pre_key: Option<SignedPreKey>,
    pub one_time_pre_keys: Vec<OneTimePreKey>,
    pub pq_pre_keys: Vec<PqPreKey>,
    pub last_resort_pq: Option<PqPreKey>,
}

/// Everything an initiator needs for PQXDH with one device.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Bundle {
    pub user_id: Ulid,
    pub device_id: u8,
    pub registration_id: u32,
    pub identity_key: Vec<u8>,
    /// `None` when the account never published its X25519 identity key.
    pub identity_agreement: Option<IdentityAgreement>,
    pub signed_pre_key: SignedPreKey,
    /// `None` when exhausted.
    pub one_time_pre_key: Option<OneTimePreKey>,
    /// A one-time PQ key, else the last-resort key (`last_resort = true`), else `None`.
    pub pq_pre_key: Option<PqPreKey>,
}

/// Remaining one-time prekeys of a device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct PreKeyCounts {
    pub one_time: u32,
    /// One-time PQ keys, excluding the last-resort key.
    pub pq: u32,
}

/// An opaque, end-to-end encrypted message queued for one device.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Envelope {
    pub user_id: Ulid,
    pub device_id: u8,
    pub message_id: Ulid,
    /// Server-assigned, store-wide strictly increasing arrival sequence (ignored on input).
    pub seq: i64,
    /// The serialized frame (ciphertext inside).
    pub payload: Bytes,
    /// `0` on input means "now".
    pub server_ts: i64,
    /// `0` = deliverable immediately.
    pub deliver_at: i64,
    /// `0` on input = the 30-day mailbox default. Not returned by `pending` (always 0 there, as in PostgreSQL).
    pub expires_at: i64,
}

/// A resumable media upload (the bytes live in the blob store).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct MediaObject {
    pub id: Ulid,
    pub owner_id: Ulid,
    /// > 0.
    pub total_size: i64,
    /// Always 65536.
    pub chunk_size: i32,
    /// > 0.
    pub chunk_count: i32,
    /// Sum of the sizes of the distinct chunks recorded.
    pub received: i64,
    /// `0` while incomplete.
    pub completed_at: i64,
    pub created_at: i64,
    pub expires_at: i64,
}

/// One recorded chunk of a media object.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct MediaChunk {
    pub media_id: Ulid,
    /// 0..chunk_count.
    pub index: i32,
    /// 1..=65536.
    pub size: i32,
    /// 32 bytes.
    pub sha256: Vec<u8>,
    pub object_key: String,
}

/// One registered number in the contact-discovery index.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DiscoveryEntry {
    pub user_id: Ulid,
    /// 0..=65535.
    pub bucket: i32,
    /// 32 bytes.
    pub tag: Vec<u8>,
}
