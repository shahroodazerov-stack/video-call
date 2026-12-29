//! The group-commit writer.
//!
//! One dedicated OS thread owns every write transaction. Async callers enqueue a job (a closure over [`W`]) and
//! await a oneshot reply. The thread takes the first queued job, drains whatever else is already queued (up to
//! `max_batch` jobs in total), applies them in order inside ONE redb write transaction, commits once and then
//! completes every waiter. Jobs validate before they mutate, so a job that fails cleanly leaves no effects and the
//! rest of the batch commits; a storage failure in the middle of the batch (or a failed commit) aborts the
//! transaction and fails every job of the batch.

use crate::error::{Corrupt, OpErr, StoreError};
use crate::tables::{COUNT, META_MAILBOX_SEQ, T, def};
use aether_core::Clock;
use redb::{ReadableTable, Table, WriteTransaction};
use std::ops::Bound;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, TryRecvError};
use std::time::{Duration, Instant};
use tokio::sync::{OwnedSemaphorePermit, oneshot};

type RawTable<'t> = Table<'t, &'static [u8], &'static [u8]>;

/// The state shared by the store handles and the writer thread.
pub(crate) struct Shared {
    pub(crate) db: redb::Database,
    pub(crate) stats: Counters,
    /// redb refuses every write after an I/O failure until the database is reopened.
    pub(crate) poisoned: std::sync::atomic::AtomicBool,
    /// Committed changes for a standby, once one is configured.
    pub(crate) feed: std::sync::OnceLock<Arc<crate::replica::Feed>>,
}

/// Watches the free space of the database's file system.
pub(crate) struct SpaceGuard {
    pub(crate) dir: std::path::PathBuf,
    pub(crate) min_free: u64,
}

impl SpaceGuard {
    /// How often the free space is re-read (one `statvfs`).
    pub(crate) const EVERY_MS: u64 = 1000;

    /// Whether the file system has less than `min_free` bytes available to this process; `false` when unknown.
    pub(crate) fn low(&self) -> bool {
        free_bytes(&self.dir).is_some_and(|f| f < self.min_free)
    }
}

/// Bytes available to unprivileged writers on the file system holding `dir`.
#[cfg(unix)]
pub(crate) fn free_bytes(dir: &std::path::Path) -> Option<u64> {
    let st = rustix::fs::statvfs(dir).ok()?;
    Some(st.f_bavail.saturating_mul(st.f_frsize))
}

/// Bytes available to unprivileged writers on the file system holding `dir` (Windows `GetDiskFreeSpaceExW`).
#[cfg(windows)]
#[allow(unsafe_code)]
pub(crate) fn free_bytes(dir: &std::path::Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetDiskFreeSpaceExW(
            lp_directory_name: *const u16,
            lp_free_bytes_available_to_caller: *mut u64,
            lp_total_number_of_bytes: *mut u64,
            lp_total_number_of_free_bytes: *mut u64,
        ) -> i32;
    }
    let target = if dir.as_os_str().is_empty() { std::path::Path::new(".") } else { dir };
    let wide: Vec<u16> = target.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
    let mut avail = 0u64;
    // SAFETY: `wide` is a NUL-terminated UTF-16 path and `avail` is a valid aligned out-pointer;
    // kernel32 writes only to `avail` and accepts null pointers for the two unused out-parameters.
    let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut avail, std::ptr::null_mut(), std::ptr::null_mut()) };
    (ok != 0).then_some(avail)
}

#[cfg(not(any(unix, windows)))]
pub(crate) fn free_bytes(_dir: &std::path::Path) -> Option<u64> {
    None
}

/// Writer counters (see [`crate::StoreStats`]).
#[derive(Default)]
pub(crate) struct Counters {
    pub(crate) commits: AtomicU64,
    pub(crate) ops: AtomicU64,
    pub(crate) max_batch_seen: AtomicU64,
    pub(crate) queue_depth: AtomicU64,
}

/// A message to the writer thread.
pub(crate) enum Msg {
    Job(Box<dyn Job>),
    /// Make every committed batch durable, then reply.
    Flush(oneshot::Sender<Result<(), StoreError>>),
    /// Finish the queued work, make it durable, reply and exit.
    Shutdown(oneshot::Sender<Result<(), StoreError>>),
}

/// One queued write operation.
pub(crate) trait Job: Send {
    /// Applies the operation; `Err` is a storage failure that aborts the batch.
    fn apply(&mut self, w: &mut W<'_>) -> Result<(), String>;
    /// Delivers the operation's result (or the batch's commit failure) to its waiter.
    fn finish(self: Box<Self>, commit: Result<(), StoreError>);
}

/// A job running the closure `f` and replying with its typed result.
pub(crate) struct TypedJob<R, F> {
    pub(crate) f: Option<F>,
    pub(crate) out: Option<Result<R, StoreError>>,
    pub(crate) reply: Option<oneshot::Sender<Result<R, StoreError>>>,
    /// Released when the job is dropped (after its waiter was answered): bounds the queue.
    pub(crate) _permit: OwnedSemaphorePermit,
}

impl<R, F> Job for TypedJob<R, F>
where
    R: Send + 'static,
    F: FnOnce(&mut W<'_>) -> Result<R, OpErr> + Send + 'static,
{
    fn apply(&mut self, w: &mut W<'_>) -> Result<(), String> {
        let Some(f) = self.f.take() else {
            return Ok(());
        };
        match f(w) {
            Ok(v) => {
                self.out = Some(Ok(v));
                Ok(())
            }
            Err(OpErr::Store(e)) => {
                self.out = Some(Err(e));
                Ok(())
            }
            Err(OpErr::Fatal(msg)) => Err(msg),
        }
    }

    fn finish(mut self: Box<Self>, commit: Result<(), StoreError>) {
        let result = match commit {
            Ok(()) => self.out.take().unwrap_or_else(|| Err(StoreError::Io("operation not applied".into()))),
            Err(e) => Err(e),
        };
        if let Some(reply) = self.reply.take() {
            // The waiter may have been cancelled; its result is then simply dropped.
            let _ = reply.send(result);
        }
    }
}

/// The write context of one batch: the transaction, lazily opened tables, the batch clock and the mailbox seq.
pub(crate) struct W<'t> {
    txn: &'t WriteTransaction,
    open: [Option<RawTable<'t>>; COUNT],
    /// The batch's "now" (store clock, Unix ms), shared by every job of the batch like PostgreSQL's `now()`.
    pub(crate) now: i64,
    /// The last assigned mailbox seq.
    pub(crate) seq: u64,
    /// Every change of the batch, encoded for the feed (`None` without a standby).
    log: Option<Vec<u8>>,
}

impl<'t> W<'t> {
    pub(crate) fn new(txn: &'t WriteTransaction, now: i64, seq: u64, log: bool) -> W<'t> {
        W { txn, open: [const { None }; COUNT], now, seq, log: log.then(Vec::new) }
    }

    fn t(&mut self, t: T) -> Result<&mut RawTable<'t>, OpErr> {
        let txn = self.txn;
        let slot = &mut self.open[t as usize];
        if slot.is_none() {
            *slot = Some(txn.open_table(def(t))?);
        }
        slot.as_mut().ok_or_else(|| OpErr::Fatal("table not open".into()))
    }

    /// Assigns the next mailbox seq.
    pub(crate) fn next_seq(&mut self) -> u64 {
        self.seq += 1;
        self.seq
    }

    /// Decodes the value under `k` with `f`.
    pub(crate) fn get_with<X>(
        &mut self,
        t: T,
        k: &[u8],
        f: impl FnOnce(&[u8]) -> Result<X, Corrupt>,
    ) -> Result<Option<X>, OpErr> {
        match self.t(t)?.get(k)? {
            Some(g) => Ok(Some(f(g.value())?)),
            None => Ok(None),
        }
    }

    /// Whether `k` exists.
    pub(crate) fn has(&mut self, t: T, k: &[u8]) -> Result<bool, OpErr> {
        Ok(self.t(t)?.get(k)?.is_some())
    }

    /// Inserts or replaces `k`.
    pub(crate) fn put(&mut self, t: T, k: &[u8], v: &[u8]) -> Result<(), OpErr> {
        self.t(t)?.insert(k, v)?;
        if let Some(log) = &mut self.log {
            crate::replica::log_put(log, t, k, v);
        }
        Ok(())
    }

    /// Removes `k`; returns whether it existed.
    pub(crate) fn del(&mut self, t: T, k: &[u8]) -> Result<bool, OpErr> {
        let existed = self.t(t)?.remove(k)?.is_some();
        self.log_del(t, k, existed);
        Ok(existed)
    }

    /// Removes `k` and decodes its old value with `f`.
    pub(crate) fn take_with<X>(
        &mut self,
        t: T,
        k: &[u8],
        f: impl FnOnce(&[u8]) -> Result<X, Corrupt>,
    ) -> Result<Option<X>, OpErr> {
        let old = match self.t(t)?.remove(k)? {
            Some(g) => Some(f(g.value())?),
            None => None,
        };
        self.log_del(t, k, old.is_some());
        Ok(old)
    }

    fn log_del(&mut self, t: T, k: &[u8], existed: bool) {
        if let Some(log) = self.log.as_mut().filter(|_| existed) {
            crate::replica::log_del(log, t, k);
        }
    }

    /// Up to `limit` entries with `lo <= key < hi` (`hi = None`: unbounded), in key order, mapped by `f`
    /// (`None` skips the entry).
    pub(crate) fn scan<X>(
        &mut self,
        t: T,
        lo: &[u8],
        hi: Option<&[u8]>,
        limit: usize,
        mut f: impl FnMut(&[u8], &[u8]) -> Result<Option<X>, Corrupt>,
    ) -> Result<Vec<X>, OpErr> {
        let mut out = Vec::new();
        if limit == 0 {
            return Ok(out);
        }
        for item in self.t(t)?.range(bounds(lo, hi))? {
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

    /// Every entry whose key starts with `prefix`, mapped by `f`.
    pub(crate) fn scan_prefix<X>(
        &mut self,
        t: T,
        prefix: &[u8],
        f: impl FnMut(&[u8], &[u8]) -> Result<Option<X>, Corrupt>,
    ) -> Result<Vec<X>, OpErr> {
        let hi = successor(prefix);
        self.scan(t, prefix, hi.as_deref(), usize::MAX, f)
    }

    /// Removes every entry with `lo <= key < hi`.
    pub(crate) fn purge(&mut self, t: T, lo: &[u8], hi: Option<&[u8]>) -> Result<(), OpErr> {
        self.t(t)?.retain_in(bounds(lo, hi), |_, _| false)?;
        if let Some(log) = &mut self.log {
            crate::replica::log_purge(log, t, lo, hi);
        }
        Ok(())
    }

    /// Removes every entry whose key starts with `prefix`.
    pub(crate) fn purge_prefix(&mut self, t: T, prefix: &[u8]) -> Result<(), OpErr> {
        let hi = successor(prefix);
        self.purge(t, prefix, hi.as_deref())
    }

    /// Closes every table (required before commit).
    fn close(self) -> (u64, Option<Vec<u8>>) {
        (self.seq, self.log)
    }
}

/// The half-open key range `[lo, hi)`.
pub(crate) fn bounds<'a>(lo: &'a [u8], hi: Option<&'a [u8]>) -> (Bound<&'a [u8]>, Bound<&'a [u8]>) {
    (Bound::Included(lo), hi.map_or(Bound::Unbounded, Bound::Excluded))
}

/// The smallest key greater than every key starting with `prefix` (`None` when there is none).
pub(crate) fn successor(prefix: &[u8]) -> Option<Vec<u8>> {
    let mut s = prefix.to_vec();
    while let Some(last) = s.pop() {
        if last != 0xFF {
            s.push(last + 1);
            return Some(s);
        }
    }
    None
}

/// Writer settings.
pub(crate) struct WriterConfig {
    pub(crate) max_batch: usize,
    pub(crate) eventual: bool,
    pub(crate) flush_interval: Duration,
    pub(crate) quick_repair: bool,
}

/// Runs the writer loop until shutdown or until every store handle is gone.
pub(crate) fn run(shared: Arc<Shared>, rx: Receiver<Msg>, cfg: WriterConfig, mut seq: u64, clock: Clock) {
    let mut batch: Vec<Box<dyn Job>> = Vec::with_capacity(cfg.max_batch);
    let mut flushes: Vec<oneshot::Sender<Result<(), StoreError>>> = Vec::new();
    let mut shutdown: Option<oneshot::Sender<Result<(), StoreError>>> = None;
    let mut dirty = false;
    let mut last_durable = Instant::now();
    let mut disconnected = false;
    loop {
        // Wait for work; in eventual mode wake up to make pending commits durable.
        let first = if dirty {
            let wait = cfg.flush_interval.saturating_sub(last_durable.elapsed());
            match rx.recv_timeout(wait) {
                Ok(m) => Some(m),
                Err(RecvTimeoutError::Timeout) => None,
                Err(RecvTimeoutError::Disconnected) => {
                    disconnected = true;
                    None
                }
            }
        } else {
            match rx.recv() {
                Ok(m) => Some(m),
                Err(_) => {
                    disconnected = true;
                    None
                }
            }
        };
        if let Some(m) = first {
            accept(m, &shared, &mut batch, &mut flushes, &mut shutdown);
        }
        while batch.len() < cfg.max_batch && shutdown.is_none() && !disconnected {
            match rx.try_recv() {
                Ok(m) => accept(m, &shared, &mut batch, &mut flushes, &mut shutdown),
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Disconnected) => disconnected = true,
            }
        }
        let stopping = shutdown.is_some() || disconnected;
        let durable = !cfg.eventual || stopping || !flushes.is_empty() || last_durable.elapsed() >= cfg.flush_interval;

        let mut result = Ok(());
        if !batch.is_empty() {
            let now = clock.now_ms();
            result = commit_batch(&shared, &mut batch, durable, cfg.quick_repair, &mut seq, now);
            let n = batch.len() as u64;
            shared.stats.ops.fetch_add(n, Ordering::Relaxed);
            shared.stats.max_batch_seen.fetch_max(n, Ordering::Relaxed);
            for job in batch.drain(..) {
                job.finish(result.clone());
            }
            if result.is_ok() {
                if durable {
                    dirty = false;
                    last_durable = Instant::now();
                } else {
                    dirty = true;
                }
            }
        } else if dirty && durable {
            result = commit_empty(&shared, cfg.quick_repair);
            if result.is_ok() {
                dirty = false;
                last_durable = Instant::now();
            }
        }
        if let Err(e) = &result {
            tracing::error!(error = %e, "store: write batch failed");
            // After an I/O failure (typically ENOSPC) redb fails every later write until the file is reopened.
            if matches!(shared.db.begin_write(), Err(redb::TransactionError::Storage(redb::StorageError::PreviousIo)))
                && !shared.poisoned.swap(true, Ordering::Relaxed)
            {
                tracing::error!("store: the database needs a reopen after an I/O failure; restart the process");
            }
        }
        for tx in flushes.drain(..) {
            let _ = tx.send(result.clone());
        }
        if let Some(tx) = shutdown.take() {
            let _ = tx.send(result);
            break;
        }
        if disconnected {
            break;
        }
    }
    tracing::debug!("store: writer stopped");
}

fn accept(
    m: Msg,
    shared: &Shared,
    batch: &mut Vec<Box<dyn Job>>,
    flushes: &mut Vec<oneshot::Sender<Result<(), StoreError>>>,
    shutdown: &mut Option<oneshot::Sender<Result<(), StoreError>>>,
) {
    match m {
        Msg::Job(j) => {
            shared.stats.queue_depth.fetch_sub(1, Ordering::Relaxed);
            batch.push(j);
        }
        Msg::Flush(tx) => flushes.push(tx),
        Msg::Shutdown(tx) => *shutdown = Some(tx),
    }
}

fn begin(shared: &Shared, durable: bool, quick_repair: bool) -> Result<WriteTransaction, StoreError> {
    let mut txn = shared.db.begin_write()?;
    txn.set_durability(if durable { redb::Durability::Immediate } else { redb::Durability::None })
        .map_err(StoreError::io)?;
    txn.set_quick_repair(quick_repair);
    Ok(txn)
}

fn commit_batch(
    shared: &Shared,
    batch: &mut [Box<dyn Job>],
    durable: bool,
    quick_repair: bool,
    seq: &mut u64,
    now: i64,
) -> Result<(), StoreError> {
    let txn = begin(shared, durable, quick_repair)?;
    let start = *seq;
    let feed = shared.feed.get();
    let mut w = W::new(&txn, now, start, feed.is_some());
    let mut fatal = None;
    for job in batch.iter_mut() {
        if let Err(msg) = job.apply(&mut w) {
            fatal = Some(msg);
            break;
        }
    }
    if fatal.is_none() && w.seq != start {
        let last = w.seq;
        if let Err(e) = w.put(T::Meta, META_MAILBOX_SEQ, &last.to_be_bytes()) {
            fatal = Some(match e {
                OpErr::Fatal(m) => m,
                OpErr::Store(e) => e.to_string(),
            });
        }
    }
    // Seqs handed out in a failed batch are never reused (gaps are allowed, reuse is not).
    let log;
    (*seq, log) = w.close();
    if let Some(msg) = fatal {
        let _ = txn.abort();
        return Err(StoreError::Io(msg));
    }
    txn.commit().map_err(StoreError::io)?;
    if let (Some(feed), Some(log)) = (feed, log.filter(|l| !l.is_empty())) {
        feed.push(crate::replica::Change::Rows(log.into()));
    }
    shared.stats.commits.fetch_add(1, Ordering::Relaxed);
    Ok(())
}

fn commit_empty(shared: &Shared, quick_repair: bool) -> Result<(), StoreError> {
    let txn = begin(shared, true, quick_repair)?;
    txn.commit().map_err(StoreError::io)?;
    shared.stats.commits.fetch_add(1, Ordering::Relaxed);
    Ok(())
}

/// Decodes a u64 `meta` value.
pub(crate) fn meta_u64_decode(b: &[u8]) -> Result<u64, Corrupt> {
    <[u8; 8]>::try_from(b).map(u64::from_be_bytes).map_err(|_| Corrupt("meta"))
}
