//! The redb tables. Every table maps raw byte keys to raw byte values (`codec` defines the layouts).
//!
//! | Table | Key | Value |
//! |---|---|---|
//! | `meta` | name | schema version (u32) / last mailbox seq (u64) |
//! | `users` | user[16] | user record |
//! | `users_by_phone` | phone_hash[32] | user[16] |
//! | `users_by_credential` | credential id | user[16] |
//! | `passkeys` | credential id | passkey record |
//! | `passkeys_by_user` | user[16] ‖ ts(created_at)[8] ‖ credential id | — |
//! | `identity_keys` | user[16] | identity record |
//! | `devices` | user[16] ‖ device | device record |
//! | `device_keys` | user[16] ‖ device | counters, last-resort id, newest two signed prekeys |
//! | `one_time_prekeys` | user[16] ‖ device ‖ key_id[4] | public key |
//! | `pq_prekeys` | user[16] ‖ device ‖ key_id[4] | kind, public key, signature |
//! | `verifications` | id[16] | verification record |
//! | `verifications_expiry` | ts(expires)[8] ‖ id[16] | — |
//! | `challenges` | nonce[32] | challenge record |
//! | `challenges_expiry` | ts(expires)[8] ‖ nonce[32] | — |
//! | `challenges_by_user` | user[16] ‖ nonce[32] | — |
//! | `provisioning` | id[16] | expiry, envelope |
//! | `provisioning_expiry` | ts(expires)[8] ‖ id[16] | — |
//! | `history` | user[16] ‖ transfer[16] ‖ idx[4] | expiry, data |
//! | `history_expiry` | ts(expires)[8] ‖ user[16] ‖ transfer[16] ‖ idx[4] | — |
//! | `mailbox` | user[16] ‖ device ‖ seq[8] | envelope record |
//! | `mailbox_by_message` | user[16] ‖ device ‖ message[16] | seq[8] |
//! | `media` | id[16] | media record (with the recorded-chunk count) |
//! | `media_chunks` | media[16] ‖ index[4] | chunk record |
//! | `media_by_owner` | owner[16] ‖ media[16] | — |
//! | `usernames` | user[16] | claimed_at, name |
//! | `usernames_by_name` | name | user[16] |
//! | `discovery` | user[16] | bucket, tag |
//! | `discovery_by_tag` | tag[32] | user[16] |
//! | `discovery_by_bucket` | bucket[2] ‖ user[16] | tag[32] |
//! | `account_deletions` | user[16] | channel, deleted_at |
//! | `kt_nodes` | level[1] ‖ index[8] | hash[32] of the perfect subtree (level 0: leaves) |
//! | `kt_accounts` | user[16] | index[8] of the account's latest key-transparency leaf |
//! | `mailbox_usage` | user[16] ‖ device | queued envelopes[4] ‖ queued payload bytes[8] (absent = empty) |
//! | `reports` | report[16] | reporter, received_at, webhook JSON (deleted once handed over) |
//! | `suspensions` | user[16], or phone_hash[32] of a deleted account | active, until, issued_at of the last action |
//! | `call_links` | token[16] | call link record |
//! | `call_links_by_user` | user[16] ‖ ts(created_at)[8] ‖ token[16] | — |
//! | `history_usage` | user[16] | history bytes held[8] (absent = none) |

use redb::TableDefinition;

pub(crate) type Def = TableDefinition<'static, &'static [u8], &'static [u8]>;

/// Table ids (index into [`DEFS`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(usize)]
pub(crate) enum T {
    Meta,
    Users,
    UsersByPhone,
    UsersByCredential,
    Passkeys,
    PasskeysByUser,
    Identity,
    Devices,
    DeviceKeys,
    OneTime,
    Pq,
    Verifications,
    VerificationsExpiry,
    Challenges,
    ChallengesExpiry,
    ChallengesByUser,
    Provisioning,
    ProvisioningExpiry,
    History,
    HistoryExpiry,
    Mailbox,
    MailboxByMessage,
    Media,
    MediaChunks,
    MediaByOwner,
    Usernames,
    UsernamesByName,
    Discovery,
    DiscoveryByTag,
    DiscoveryByBucket,
    Deletions,
    KtNodes,
    KtAccounts,
    MailboxUsage,
    Reports,
    Suspensions,
    CallLinks,
    CallLinksByUser,
    HistoryUsage,
    DeliveryKeys,
}

/// Number of tables.
pub(crate) const COUNT: usize = T::DeliveryKeys as usize + 1;

/// Definitions, in [`T`] order.
pub(crate) const DEFS: [Def; COUNT] = [
    TableDefinition::new("meta"),
    TableDefinition::new("users"),
    TableDefinition::new("users_by_phone"),
    TableDefinition::new("users_by_credential"),
    TableDefinition::new("passkeys"),
    TableDefinition::new("passkeys_by_user"),
    TableDefinition::new("identity_keys"),
    TableDefinition::new("devices"),
    TableDefinition::new("device_keys"),
    TableDefinition::new("one_time_prekeys"),
    TableDefinition::new("pq_prekeys"),
    TableDefinition::new("verifications"),
    TableDefinition::new("verifications_expiry"),
    TableDefinition::new("challenges"),
    TableDefinition::new("challenges_expiry"),
    TableDefinition::new("challenges_by_user"),
    TableDefinition::new("provisioning"),
    TableDefinition::new("provisioning_expiry"),
    TableDefinition::new("history"),
    TableDefinition::new("history_expiry"),
    TableDefinition::new("mailbox"),
    TableDefinition::new("mailbox_by_message"),
    TableDefinition::new("media"),
    TableDefinition::new("media_chunks"),
    TableDefinition::new("media_by_owner"),
    TableDefinition::new("usernames"),
    TableDefinition::new("usernames_by_name"),
    TableDefinition::new("discovery"),
    TableDefinition::new("discovery_by_tag"),
    TableDefinition::new("discovery_by_bucket"),
    TableDefinition::new("account_deletions"),
    TableDefinition::new("kt_nodes"),
    TableDefinition::new("kt_accounts"),
    TableDefinition::new("mailbox_usage"),
    TableDefinition::new("reports"),
    TableDefinition::new("suspensions"),
    TableDefinition::new("call_links"),
    TableDefinition::new("call_links_by_user"),
    TableDefinition::new("history_usage"),
    TableDefinition::new("delivery_keys"),
];

/// The definition of `t`.
#[inline]
pub(crate) fn def(t: T) -> Def {
    DEFS[t as usize]
}

/// Tables of earlier layouts, deleted when found. `mailbox_expiry` indexed rows by expiry; the sweep now walks
/// the mailbox with a cursor instead, saving one B-tree update on every enqueue and every acknowledgement.
pub(crate) const RETIRED: [Def; 1] = [TableDefinition::new("mailbox_expiry")];

/// `meta` key of the schema version.
pub(crate) const META_SCHEMA: &[u8] = b"schema_version";
/// `meta` key of the last assigned mailbox seq.
pub(crate) const META_MAILBOX_SEQ: &[u8] = b"mailbox_seq";
/// `meta` key of the key-transparency log size (u64).
pub(crate) const META_KT_SIZE: &[u8] = b"kt_size";
/// `meta` key of a standby's place in the change feed (epoch u64, seq u64).
pub(crate) const META_REPLICA_POS: &[u8] = b"replica_pos";
/// `meta` key set once identities that predate the log have been appended.
pub(crate) const META_KT_BACKFILLED: &[u8] = b"kt_backfilled";

/// The on-disk schema version this build reads and writes. Version 1 files are upgraded in place on open (2 added
/// `mailbox_usage`, rebuilt from the mailbox).
pub(crate) const SCHEMA_VERSION: u32 = 2;
