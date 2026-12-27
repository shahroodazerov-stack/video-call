//! The store handle: opening, the read path, the write path into the group-commit writer, stats and shutdown.

use crate::error::{Corrupt, OpErr, StoreError};
use crate::tables::{COUNT, DEFS, META_MAILBOX_SEQ, META_SCHEMA, SCHEMA_VERSION, T, def};
use crate::writer::{self, Counters, Msg, Shared, TypedJob, W, WriterConfig};
use aether_core::Clock;
use redb::{ReadOnlyTable, ReadableDatabase, ReadableTable};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;
use tokio::sync::{Semaphore, oneshot};

/// When a committed write becomes durable.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Durability {
    /// Every batch is fsynced before its waiters are answered (a crash loses nothing that was acknowledged).
    #[default]
    Immediate,
    /// Batches are committed without fsync and made durable at most `flush_interval` later (or by
    /// [`Store::flush`] / [`Store::close`]). A crash can lose the last `flush_interval` of acknowledged writes but
    /// never leaves a partial transaction.
    Eventual,
}

/// Store configuration.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StoreOptions {
    /// redb page cache, in bytes (default 32 MiB).
    pub cache_bytes: usize,
    /// Commit durability (default [`Durability::Immediate`]).
    pub durability: Durability,
    /// Most operations applied in one write transaction (default 256, minimum 1).
    pub max_batch: usize,
    /// Most operations queued for the writer; further writers wait (async backpressure). Default 4096.
    pub max_queue: usize,
    /// [`Durability::Eventual`] only: the longest a committed batch stays non-durable (default 1 s).
    pub flush_interval: Duration,
    /// redb quick-repair: commits also persist the allocator state (2-phase commit, about one extra fsync) so a
    /// restart after a crash does not walk the whole file. Default `false`.
    pub quick_repair: bool,
    /// Most envelopes queued for one device; further envelopes for it are refused until it drains. Default 50 000.
    pub mailbox_max_envelopes: u32,
    /// Most payload bytes queued for one device. Default 64 MiB.
    pub mailbox_max_bytes: u64,
    /// Free space to keep on the database's file system: below it, writes that grow the database fail with
    /// [`StoreError::Full`] while deletions and acknowledgements (which need a little space themselves in a
    /// copy-on-write B-tree) still run. Checked once a second. Default 256 MiB; 0 disables the check.
    pub min_free_bytes: u64,
    /// Upload bytes one account may hold at a time (declared sizes of its unexpired uploads, complete or not);
    /// [`Store::create_media`] fails with [`StoreError::QuotaExceeded`] past it. Default 4 GiB; 0 disables it.
    pub media_quota_bytes: u64,
    /// History-transfer bytes one account may hold at a time, over all its transfers (chunks live in the database
    /// for up to a day); [`Store::put_history_chunk`] fails with [`StoreError::QuotaExceeded`] past it. Default
    /// 1 GiB; 0 disables it.
    pub history_quota_bytes: u64,
    /// Compact the file when it is opened if at least this many bytes of it are free pages (and they are at least
    /// a quarter of the file): redb reuses freed pages but never returns them to the file system, so after a burst
    /// of queued messages drains the file would otherwise stay at its high-water mark. Default 64 MiB; 0 never
    /// compacts.
    pub compact_min_free_bytes: u64,
}

impl Default for StoreOptions {
    fn default() -> Self {
        StoreOptions {
            cache_bytes: 32 << 20,
            durability: Durability::Immediate,
            max_batch: 256,
            max_queue: 4096,
            flush_interval: Duration::from_secs(1),
            quick_repair: false,
            mailbox_max_envelopes: 50_000,
            mailbox_max_bytes: 64 << 20,
            min_free_bytes: 256 << 20,
            media_quota_bytes: 4 << 30,
            history_quota_bytes: 1 << 30,
            compact_min_free_bytes: 64 << 20,
        }
    }
}

/// Writer counters, for metrics.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct StoreStats {
    /// Write transactions committed (batches plus durability flushes).
    pub commits: u64,
    /// Write operations applied.
    pub ops: u64,
    /// Largest number of operations applied in one transaction so far.
    pub max_batch_seen: u64,
    /// Operations queued and not yet taken by the writer.
    pub queue_depth: u64,
    /// Size of the database file in bytes.
    pub file_bytes: u64,
    /// Envelopes refused because their device's mailbox was full.
    pub mailbox_full: u64,
}

/// The embedded store. Cheap to clone (one `Arc`); every clone is the same database.
///
/// Reads are synchronous and run on the caller's thread in a redb read transaction (a consistent snapshot).
/// Writes are `async` and run on the single writer thread, group-committed.
#[derive(Clone)]
pub struct Store {
    pub(crate) inner: Arc<Inner>,
}

pub(crate) struct Inner {
    shared: Arc<Shared>,
    sender: mpsc::Sender<Msg>,
    permits: Arc<Semaphore>,
    closed: AtomicBool,
    clock: Clock,
    path: PathBuf,
    thread: Mutex<Option<JoinHandle<()>>>,
    /// Where the next mailbox sweep resumes (empty = the start).
    pub(crate) mailbox_cursor: Mutex<Vec<u8>>,
    /// Per-device mailbox bounds.
    pub(crate) quota: crate::mailbox::Quota,
    /// [`StoreOptions::media_quota_bytes`] (0 = none).
    pub(crate) media_quota: u64,
    /// [`StoreOptions::history_quota_bytes`] (0 = none).
    pub(crate) history_quota: u64,
    /// Envelopes refused by [`Inner::quota`].
    pub(crate) mailbox_full: AtomicU64,
    /// The free-space reserve, if any, and whether the disk was below it at the last check (taken at most once a
    /// second, by whichever caller asks first).
    space: Option<writer::SpaceGuard>,
    space_low: AtomicBool,
    space_checked_ms: AtomicU64,
    opened: std::time::Instant,
    /// Keeps a temporary database's directory alive; dropped last.
    _temp: Option<tempfile::TempDir>,
}

impl Drop for Inner {
    fn drop(&mut self) {
        let (tx, _rx) = oneshot::channel();
        let _ = self.sender.send(Msg::Shutdown(tx));
        let handle = self.thread.lock().ok().and_then(|mut h| h.take());
        if let Some(h) = handle {
            // The writer finishes the queued batch, makes it durable and exits; nothing else can be queued.
            let _ = h.join();
        }
    }
}

impl std::fmt::Debug for Store {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Store").field("path", &self.inner.path).finish_non_exhaustive()
    }
}

const WRITER_STACK: usize = 512 << 10;

impl Store {
    /// Opens (creating if needed) the database file at `path`.
    ///
    /// Refuses a file whose schema version is newer than this build. After an unclean shutdown redb repairs the
    /// file during the open (progress is logged).
    pub fn open(path: &Path, opts: StoreOptions, clock: Clock) -> Result<Store, StoreError> {
        Store::open_at(path.to_path_buf(), opts, clock, None)
    }

    /// A database in a fresh temporary directory, deleted when the last handle is dropped (tests).
    /// Uses [`Durability::Eventual`]: a temporary database has nothing to make durable.
    pub fn open_temporary(clock: Clock) -> Result<Store, StoreError> {
        Store::open_temporary_with(StoreOptions { durability: Durability::Eventual, ..StoreOptions::default() }, clock)
    }

    /// Like [`Store::open_temporary`] with explicit options.
    pub fn open_temporary_with(opts: StoreOptions, clock: Clock) -> Result<Store, StoreError> {
        let dir = tempfile::Builder::new().prefix("aether-store-").tempdir().map_err(StoreError::io)?;
        let path = dir.path().join("aether.redb");
        Store::open_at(path, opts, clock, Some(dir))
    }

    fn open_at(
        path: PathBuf,
        opts: StoreOptions,
        clock: Clock,
        temp: Option<tempfile::TempDir>,
    ) -> Result<Store, StoreError> {
        let mut builder = redb::Database::builder();
        builder.set_cache_size(opts.cache_bytes);
        builder.set_repair_callback(|s| {
            tracing::warn!(progress = s.progress(), "store: repairing the database after an unclean shutdown");
        });
        let mut db = builder.create(&path).map_err(StoreError::io)?;
        if opts.compact_min_free_bytes > 0 {
            compact_if_sparse(&mut db, &path, opts.compact_min_free_bytes)?;
        }
        let seq = init_schema(&db)?;
        let space = (opts.min_free_bytes > 0).then(|| writer::SpaceGuard {
            dir: path.parent().map_or_else(|| PathBuf::from("."), Path::to_path_buf),
            min_free: opts.min_free_bytes,
        });
        let space_low = AtomicBool::new(space.as_ref().is_some_and(writer::SpaceGuard::low));
        let shared = Arc::new(Shared {
            db,
            stats: Counters::default(),
            poisoned: AtomicBool::new(false),
            feed: std::sync::OnceLock::new(),
        });
        let (sender, rx) = mpsc::channel();
        let cfg = WriterConfig {
            max_batch: opts.max_batch.max(1),
            eventual: opts.durability == Durability::Eventual,
            flush_interval: opts.flush_interval,
            quick_repair: opts.quick_repair,
        };
        let writer_shared = shared.clone();
        let writer_clock = clock.clone();
        let thread = std::thread::Builder::new()
            .name("aether-store-writer".into())
            .stack_size(WRITER_STACK)
            .spawn(move || writer::run(writer_shared, rx, cfg, seq, writer_clock))
            .map_err(StoreError::io)?;
        tracing::info!(path = %path.display(), mailbox_seq = seq, "store: opened");
        Ok(Store {
            inner: Arc::new(Inner {
                shared,
                sender,
                permits: Arc::new(Semaphore::new(opts.max_queue.max(1))),
                closed: AtomicBool::new(false),
                clock,
                path,
                thread: Mutex::new(Some(thread)),
                mailbox_cursor: Mutex::new(Vec::new()),
                quota: crate::mailbox::Quota {
                    envelopes: opts.mailbox_max_envelopes.max(1),
                    bytes: opts.mailbox_max_bytes.max(1),
                },
                mailbox_full: AtomicU64::new(0),
                media_quota: opts.media_quota_bytes,
                history_quota: opts.history_quota_bytes,
                space,
                space_low,
                space_checked_ms: AtomicU64::new(0),
                opened: std::time::Instant::now(),
                _temp: temp,
            }),
        })
    }

    /// The database file.
    pub fn path(&self) -> &Path {
        &self.inner.path
    }

    /// The store clock.
    pub fn clock(&self) -> &Clock {
        &self.inner.clock
    }

    /// Writer counters and the file size.
    pub fn stats(&self) -> StoreStats {
        let c = &self.inner.shared.stats;
        StoreStats {
            commits: c.commits.load(Ordering::Relaxed),
            ops: c.ops.load(Ordering::Relaxed),
            max_batch_seen: c.max_batch_seen.load(Ordering::Relaxed),
            queue_depth: c.queue_depth.load(Ordering::Relaxed),
            file_bytes: std::fs::metadata(&self.inner.path).map(|m| m.len()).unwrap_or(0),
            mailbox_full: self.inner.mailbox_full.load(Ordering::Relaxed),
        }
    }

    /// Whether free disk space is below [`StoreOptions::min_free_bytes`] (growing writes fail with
    /// [`StoreError::Full`]).
    pub fn space_low(&self) -> bool {
        let i = &self.inner;
        let Some(g) = &i.space else { return false };
        let now = i.opened.elapsed().as_millis() as u64 + writer::SpaceGuard::EVERY_MS;
        let last = i.space_checked_ms.load(Ordering::Relaxed);
        if now.saturating_sub(last) >= writer::SpaceGuard::EVERY_MS
            && i.space_checked_ms.compare_exchange(last, now, Ordering::Relaxed, Ordering::Relaxed).is_ok()
        {
            let low = g.low();
            if i.space_low.swap(low, Ordering::Relaxed) != low {
                if low {
                    tracing::error!(dir = %g.dir.display(), reserve = g.min_free, "store: disk almost full, refusing growing writes");
                } else {
                    tracing::warn!("store: disk space recovered, accepting writes again");
                }
            }
        }
        i.space_low.load(Ordering::Relaxed)
    }

    /// Whether the database failed an I/O operation and refuses writes until it is reopened (restart the process).
    pub fn poisoned(&self) -> bool {
        self.inner.shared.poisoned.load(Ordering::Relaxed)
    }

    /// `Err(Full)` while the disk is almost full: called first by every operation that grows the database.
    pub(crate) fn room(&self) -> Result<(), StoreError> {
        if self.space_low() { Err(StoreError::Full) } else { Ok(()) }
    }

    /// Makes every write acknowledged so far durable (a no-op with [`Durability::Immediate`]).
    pub async fn flush(&self) -> Result<(), StoreError> {
        let (tx, rx) = oneshot::channel();
        self.inner.sender.send(Msg::Flush(tx)).map_err(|_| StoreError::Closed)?;
        rx.await.map_err(|_| StoreError::Closed)?
    }

    /// Stops accepting writes, lets the writer finish the queued ones, makes them durable and stops the writer.
    /// Reads keep working until the last handle is dropped (which releases the file).
    pub async fn close(&self) -> Result<(), StoreError> {
        if self.inner.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        let (tx, rx) = oneshot::channel();
        self.inner.sender.send(Msg::Shutdown(tx)).map_err(|_| StoreError::Closed)?;
        rx.await.map_err(|_| StoreError::Closed)?
    }

    /// Runs `f` on the writer thread inside the current batch transaction.
    pub(crate) async fn write<R, F>(&self, f: F) -> Result<R, StoreError>
    where
        R: Send + 'static,
        F: FnOnce(&mut W<'_>) -> Result<R, OpErr> + Send + 'static,
    {
        if self.inner.closed.load(Ordering::Acquire) {
            return Err(StoreError::Closed);
        }
        let permit = self.inner.permits.clone().acquire_owned().await.map_err(|_| StoreError::Closed)?;
        let (tx, rx) = oneshot::channel();
        let job = Box::new(TypedJob { f: Some(f), out: None, reply: Some(tx), _permit: permit });
        let depth = &self.inner.shared.stats.queue_depth;
        depth.fetch_add(1, Ordering::Relaxed);
        if self.inner.sender.send(Msg::Job(job)).is_err() {
            depth.fetch_sub(1, Ordering::Relaxed);
            return Err(StoreError::Closed);
        }
        rx.await.map_err(|_| StoreError::Closed)?
    }

    pub(crate) fn shared(&self) -> &Shared {
        &self.inner.shared
    }

    /// Begins a raw redb read transaction (whole-database copies).
    pub(crate) fn begin_read(&self) -> Result<redb::ReadTransaction, StoreError> {
        Ok(self.inner.shared.db.begin_read()?)
    }

    /// Begins a read snapshot.
    pub(crate) fn rtx(&self) -> Result<Rtx, StoreError> {
        Ok(Rtx(self.inner.shared.db.begin_read()?))
    }
}

/// A read snapshot.
pub(crate) struct Rtx(redb::ReadTransaction);

pub(crate) type RoTable = ReadOnlyTable<&'static [u8], &'static [u8]>;

impl Rtx {
    pub(crate) fn t(&self, t: T) -> Result<RoTable, StoreError> {
        Ok(self.0.open_table(def(t))?)
    }
}

/// Decodes the value under `k` in a read-only table.
pub(crate) fn rget<X>(
    t: &RoTable,
    k: &[u8],
    f: impl FnOnce(&[u8]) -> Result<X, Corrupt>,
) -> Result<Option<X>, StoreError> {
    match t.get(k)? {
        Some(g) => Ok(Some(f(g.value())?)),
        None => Ok(None),
    }
}

/// Up to `limit` entries with `lo <= key < hi` (`hi = None`: unbounded) of a read-only table, mapped by `f`
/// (`None` skips the entry).
pub(crate) fn rscan<X>(
    t: &RoTable,
    lo: &[u8],
    hi: Option<&[u8]>,
    limit: usize,
    mut f: impl FnMut(&[u8], &[u8]) -> Result<Option<X>, Corrupt>,
) -> Result<Vec<X>, StoreError> {
    let mut out = Vec::new();
    if limit == 0 {
        return Ok(out);
    }
    for item in t.range(writer::bounds(lo, hi))? {
        let (k, v) = item?;
        if let Some(x) = f(k.value(), v.value())? {
            out.push(x);
            if out.len() >= limit {
                break;
            }
        }
    }
    Ok(out)
}

/// Every entry of a read-only table whose key starts with `prefix`, mapped by `f`.
pub(crate) fn rscan_prefix<X>(
    t: &RoTable,
    prefix: &[u8],
    f: impl FnMut(&[u8], &[u8]) -> Result<Option<X>, Corrupt>,
) -> Result<Vec<X>, StoreError> {
    let hi = writer::successor(prefix);
    rscan(t, prefix, hi.as_deref(), usize::MAX, f)
}

/// Creates every table, checks the schema version and loads the mailbox seq.
fn init_schema(db: &redb::Database) -> Result<u64, StoreError> {
    let txn = db.begin_write()?;
    let seq;
    {
        for d in DEFS.iter().take(COUNT) {
            txn.open_table(*d)?;
        }
        for d in crate::tables::RETIRED {
            txn.delete_table(d)?;
        }
        let mut meta = txn.open_table(def(T::Meta))?;
        let version = match meta.get(META_SCHEMA)? {
            Some(v) => Some(<[u8; 4]>::try_from(v.value()).map(u32::from_be_bytes).map_err(|_| Corrupt("meta"))?),
            None => None,
        };
        match version {
            None => {
                meta.insert(META_SCHEMA, &SCHEMA_VERSION.to_be_bytes()[..])?;
            }
            Some(v) if v > SCHEMA_VERSION => {
                return Err(StoreError::Io(format!(
                    "database schema version {v} is newer than this binary ({SCHEMA_VERSION})"
                )));
            }
            Some(1) => {
                drop(meta);
                let devices = crate::mailbox::rebuild_usage(&txn)?;
                tracing::info!(devices, "store: upgraded schema 1 -> 2 (mailbox usage rebuilt)");
                meta = txn.open_table(def(T::Meta))?;
                meta.insert(META_SCHEMA, &SCHEMA_VERSION.to_be_bytes()[..])?;
            }
            Some(v) if v < SCHEMA_VERSION => {
                return Err(StoreError::Io(format!("database schema version {v} is not supported")));
            }
            Some(_) => {}
        }
        seq = match meta.get(META_MAILBOX_SEQ)? {
            Some(v) => writer::meta_u64_decode(v.value())?,
            None => 0,
        };
    }
    txn.commit().map_err(StoreError::io)?;
    Ok(seq)
}

impl aether_core::token::DeviceAuthKeys for Store {
    fn device_auth_key(&self, user: &aether_core::Ulid, device: u8) -> Option<Vec<u8>> {
        // A suspended account has no usable device, so every token it holds stops working.
        match self.suspended(user).and_then(|s| if s { Ok(None) } else { self.device_auth_key_of(user, device) }) {
            Ok(k) => k,
            Err(e) => {
                tracing::warn!(error = %e, "store: device auth key lookup failed");
                None
            }
        }
    }
}

/// Free pages in the file: its length less the pages the allocator has handed out.
fn free_bytes(db: &redb::Database, file_bytes: u64) -> Result<u64, StoreError> {
    let tx = db.begin_write()?;
    let stats = tx.stats()?;
    tx.abort()?;
    Ok(file_bytes.saturating_sub(stats.allocated_pages() * stats.page_size() as u64))
}

/// [`StoreOptions::compact_min_free_bytes`]: runs before any reader or the writer thread exists, so the
/// exclusive `compact` cannot wait on anything.
fn compact_if_sparse(db: &mut redb::Database, path: &Path, min_free: u64) -> Result<(), StoreError> {
    let len = || std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let before = len();
    let free = free_bytes(db, before)?;
    if !should_compact(before, free, min_free) {
        return Ok(());
    }
    tracing::info!(file_bytes = before, free_bytes = free, "store: compacting the database");
    let started = std::time::Instant::now();
    match db.compact(redb::CompactionMode::Balanced) {
        Ok(_) => tracing::info!(
            file_bytes = len(),
            reclaimed = before.saturating_sub(len()),
            ms = started.elapsed().as_millis() as u64,
            "store: compacted"
        ),
        // A full disk or a failed fsync leaves the database as it was: start uncompacted rather than not at all.
        Err(e) => tracing::warn!(error = %e, "store: compaction failed; continuing with the file as it is"),
    }
    Ok(())
}

/// Whether `free` of a `file`-byte database is worth a compaction pass.
pub(crate) fn should_compact(file: u64, free: u64, min_free: u64) -> bool {
    min_free > 0 && free >= min_free && free.saturating_mul(4) >= file
}

#[cfg(test)]
mod compact_tests {
    use super::should_compact;

    #[test]
    fn compaction_needs_enough_free_pages() {
        const MIB: u64 = 1 << 20;
        assert!(should_compact(200 * MIB, 64 * MIB, 64 * MIB));
        assert!(!should_compact(200 * MIB, 63 * MIB, 64 * MIB), "under the floor");
        assert!(!should_compact(1000 * MIB, 200 * MIB, 64 * MIB), "under a quarter of the file");
        assert!(!should_compact(200 * MIB, 200 * MIB, 0), "disabled");
    }
}
