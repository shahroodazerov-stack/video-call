//! The store's error model: the Go gateway's sentinel errors (`store.ErrNotFound`, …) plus the two conditions an
//! embedded engine adds (a closed store and an opaque storage failure).

/// Why a store call failed.
///
/// The first five variants are the Go sentinels (`internal/store/store.go`) with their exact texts. `InvalidInput`
/// carries what PostgreSQL's CHECK / foreign-key violation would have reported (callers map it to HTTP 400).
/// `Closed` and `Io` are opaque backend failures (callers answer 500 / relay `INTERNAL`).
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum StoreError {
    /// `store: not found`.
    #[error("store: not found")]
    NotFound,
    /// `store: conflict` (a unique key is taken).
    #[error("store: conflict")]
    Conflict,
    /// `store: companion device limit reached` (all ids 2..=6 are in use).
    #[error("store: companion device limit reached")]
    DeviceLimit,
    /// `store: identity key mismatch`. Declared for parity with Go; no store method returns it.
    #[error("store: identity key mismatch")]
    IdentityKey,
    /// `store: invalid input` (a PostgreSQL CHECK or foreign-key constraint would have failed).
    #[error("store: invalid input: {0}")]
    InvalidInput(String),
    /// The store was closed (or its writer thread is gone); no further writes are accepted.
    #[error("store: closed")]
    Closed,
    /// The disk's free space is below [`crate::StoreOptions::min_free_bytes`]: writes that grow the database are
    /// refused (deletions, acknowledgements and small bookkeeping writes still run) until space is freed.
    #[error("store: storage full")]
    Full,
    /// The account's media quota ([`crate::StoreOptions::media_quota_bytes`]) would be exceeded.
    #[error("store: quota exceeded")]
    QuotaExceeded,
    /// An I/O, corruption or engine failure. Opaque to callers.
    #[error("store: io: {0}")]
    Io(String),
}

impl StoreError {
    pub(crate) fn invalid(what: &str) -> StoreError {
        StoreError::InvalidInput(what.to_owned())
    }

    pub(crate) fn io(e: impl std::fmt::Display) -> StoreError {
        StoreError::Io(e.to_string())
    }
}

/// The failure of one operation applied inside the writer's batch transaction.
#[derive(Debug)]
pub(crate) enum OpErr {
    /// A clean, logical failure: the operation validated before mutating, so it left no effects and the rest of the
    /// batch commits normally.
    Store(StoreError),
    /// A storage failure in the middle of the transaction: the whole batch is aborted and every operation in it
    /// fails with this error.
    Fatal(String),
}

impl From<StoreError> for OpErr {
    fn from(e: StoreError) -> Self {
        OpErr::Store(e)
    }
}

impl From<redb::StorageError> for OpErr {
    fn from(e: redb::StorageError) -> Self {
        OpErr::Fatal(e.to_string())
    }
}

impl From<redb::TableError> for OpErr {
    fn from(e: redb::TableError) -> Self {
        OpErr::Fatal(e.to_string())
    }
}

impl From<Corrupt> for OpErr {
    fn from(e: Corrupt) -> Self {
        OpErr::Fatal(e.to_string())
    }
}

impl From<Corrupt> for StoreError {
    fn from(e: Corrupt) -> Self {
        StoreError::Io(e.to_string())
    }
}

impl From<redb::StorageError> for StoreError {
    fn from(e: redb::StorageError) -> Self {
        StoreError::io(e)
    }
}

impl From<redb::TableError> for StoreError {
    fn from(e: redb::TableError) -> Self {
        StoreError::io(e)
    }
}

impl From<redb::TransactionError> for StoreError {
    fn from(e: redb::TransactionError) -> Self {
        StoreError::io(e)
    }
}

/// A stored record that does not decode (wrong format version or truncated).
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("store: corrupt {0} record")]
pub(crate) struct Corrupt(pub &'static str);

/// Shorthand for a clean logical failure inside a write operation.
pub(crate) fn fail<T>(e: StoreError) -> Result<T, OpErr> {
    Err(OpErr::Store(e))
}
