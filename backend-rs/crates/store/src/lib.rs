//! Embedded, ACID persistence for the Aether gateway, replacing the Go gateway's PostgreSQL (and the state it kept
//! in Redis): accounts and devices, short-lived auth state, PQXDH prekeys, the offline mailbox, media upload
//! metadata and the public directory.
//!
//! Engine: [redb](https://docs.rs/redb) (pure Rust, one file, copy-on-write B-trees, no background threads).
//!
//! * **Reads** are synchronous methods running in a redb read transaction (a consistent snapshot) on the caller's
//!   thread; each is a point lookup or a bounded range scan (O(log n) + result size).
//! * **Writes** are `async` methods executed by one dedicated writer thread with group commit: it applies every
//!   operation already queued (up to [`StoreOptions::max_batch`]) in one write transaction and commits once.
//!   Operations validate before they mutate, so a failing operation never affects the others in its batch.
//!
//! Semantics follow the Go gateway's PostgreSQL store (`backend/internal/store/postgres`), including its CHECK
//! constraints (reported as [`StoreError::InvalidInput`]) and cascades; see `docs/contract/06-storage-infra.md`.
//! Times are `i64` Unix milliseconds, `0` meaning unset.

mod accounts;
mod codec;
mod directory;
mod error;
mod keys;
mod kt;
mod links;
mod mailbox;
mod media;
mod model;
mod moderation;
mod replica;
mod snapshot;
mod store;
mod sweep;
mod tables;
mod writer;

pub use directory::valid_username;
pub use error::StoreError;
pub use kt::{
    KtProof, leaf_data as kt_leaf_data, leaf_hash as kt_leaf_hash, verify_consistency as kt_verify_consistency,
    verify_inclusion as kt_verify_inclusion,
};
pub use links::{CALL_LINK_TTL_MS, CallLink, MAX_CALL_LINKS};
pub use model::*;
pub use moderation::QueuedReport;
pub use replica::{Change, Feed, Position, REPLICA_LAYOUT, Replica};
pub use snapshot::SnapshotStats;
pub use store::{Durability, Store, StoreOptions, StoreStats};
pub use sweep::SweepStats;
