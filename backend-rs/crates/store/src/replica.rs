//! Change feed for a standby: the puts and deletes of every committed batch, and the database that applies them.
//!
//! The writer appends each committed batch to a bounded in-memory [`Feed`]; a follower reads it by position. A follower
//! too far behind starts again from a snapshot. A batch is appended just after its commit, so a snapshot may already
//! contain the first batch that follows it: operations are absolute (put, delete, delete range), so applying that batch
//! twice, in order, ends in the same state.

use crate::error::StoreError;
use crate::store::Store;
use crate::tables::{COUNT, DEFS, META_REPLICA_POS, SCHEMA_VERSION, T, def};
use crate::writer::bounds;
use bytes::Bytes;
use redb::{ReadableDatabase, ReadableTable};
use std::collections::VecDeque;
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use tokio::sync::watch;

/// Layouts must match exactly on both sides: the schema version and the number of tables.
pub const REPLICA_LAYOUT: u32 = SCHEMA_VERSION << 16 | COUNT as u32;

const PUT: u8 = 1;
const DEL: u8 = 2;
const PURGE: u8 = 3;
/// Snapshot rows sent per chunk.
const CHUNK: usize = 256 << 10;

/// A place in a feed. The epoch changes whenever the feed starts empty (every process start).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Position {
    pub epoch: u64,
    pub seq: u64,
}

/// One change.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Change {
    /// The encoded operations of one committed batch.
    Rows(Bytes),
    /// A blob was written or removed (its key below the blob root; a removed directory ends in `/`).
    Blob { key: String, removed: bool },
}

impl Change {
    fn len(&self) -> usize {
        64 + match self {
            Change::Rows(b) => b.len(),
            Change::Blob { key, .. } => key.len(),
        }
    }
}

struct Ring {
    /// Seq of the last change ever appended.
    last: u64,
    bytes: usize,
    changes: VecDeque<Change>,
}

/// Recent changes, oldest dropped first once they exceed the capacity.
pub struct Feed {
    epoch: u64,
    capacity: usize,
    ring: Mutex<Ring>,
    last: watch::Sender<u64>,
}

impl Feed {
    fn new(capacity: usize) -> Feed {
        let ring = Ring { last: 0, bytes: 0, changes: VecDeque::new() };
        let epoch = u64::from_be_bytes(aether_core::rand::bytes());
        Feed { epoch, capacity, ring: Mutex::new(ring), last: watch::channel(0).0 }
    }

    fn ring(&self) -> MutexGuard<'_, Ring> {
        self.ring.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Appends a change.
    pub fn push(&self, c: Change) {
        let mut r = self.ring();
        r.last += 1;
        r.bytes += c.len();
        r.changes.push_back(c);
        while r.bytes > self.capacity {
            let Some(old) = r.changes.pop_front() else { break };
            r.bytes -= old.len();
        }
        self.last.send_replace(r.last);
    }

    /// The change after `pos`: `Ok(None)` when there is none yet, `Err(())` when it is no longer (or never was) here.
    #[allow(clippy::result_unit_err)]
    pub fn after(&self, pos: Position) -> Result<Option<Change>, ()> {
        let r = self.ring();
        if pos.epoch != self.epoch || pos.seq > r.last {
            return Err(());
        }
        let behind = (r.last - pos.seq) as usize;
        match r.changes.len().checked_sub(behind) {
            Some(i) => Ok(r.changes.get(i).cloned()),
            None => Err(()),
        }
    }

    /// Wakes when a change is appended.
    pub fn watch(&self) -> watch::Receiver<u64> {
        self.last.subscribe()
    }
}

fn enc_part(out: &mut Vec<u8>, b: &[u8]) {
    // Keys and values are bounded far below 4 GiB by input validation.
    out.extend_from_slice(&(b.len() as u32).to_be_bytes());
    out.extend_from_slice(b);
}

pub(crate) fn log_put(out: &mut Vec<u8>, t: T, k: &[u8], v: &[u8]) {
    out.extend_from_slice(&[PUT, t as u8]);
    enc_part(out, k);
    enc_part(out, v);
}

pub(crate) fn log_del(out: &mut Vec<u8>, t: T, k: &[u8]) {
    out.extend_from_slice(&[DEL, t as u8]);
    enc_part(out, k);
}

/// An empty `hi` stands for "no upper bound" (no range the store purges ends at the empty key).
pub(crate) fn log_purge(out: &mut Vec<u8>, t: T, lo: &[u8], hi: Option<&[u8]>) {
    out.extend_from_slice(&[PURGE, t as u8]);
    enc_part(out, lo);
    enc_part(out, hi.unwrap_or_default());
}

fn bad() -> StoreError {
    StoreError::Io("replica: malformed change".into())
}

fn part<'a>(b: &mut &'a [u8]) -> Result<&'a [u8], StoreError> {
    let (n, rest) = b.split_first_chunk::<4>().ok_or_else(bad)?;
    let (p, rest) = rest.split_at_checked(u32::from_be_bytes(*n) as usize).ok_or_else(bad)?;
    *b = rest;
    Ok(p)
}

impl Store {
    /// Starts recording changes (kept up to `capacity` bytes); later calls return the same feed.
    pub fn feed(&self, capacity: usize) -> Arc<Feed> {
        self.shared().feed.get_or_init(|| Arc::new(Feed::new(capacity))).clone()
    }

    /// Hands the whole database to `emit` as encoded puts, from one read snapshot, and returns its place in `feed`.
    /// Blocking. `emit` returns `false` to stop early.
    pub fn dump(&self, feed: &Feed, mut emit: impl FnMut(Bytes) -> bool) -> Result<Option<Position>, StoreError> {
        let (read, pos) = {
            let r = feed.ring();
            (self.begin_read()?, Position { epoch: feed.epoch, seq: r.last })
        };
        let mut out = Vec::with_capacity(CHUNK + 4096);
        for (i, d) in DEFS.iter().enumerate() {
            for row in read.open_table(*d)?.iter()? {
                let (k, v) = row?;
                out.extend_from_slice(&[PUT, i as u8]);
                enc_part(&mut out, k.value());
                enc_part(&mut out, v.value());
                if out.len() >= CHUNK
                    && !emit(Bytes::from(std::mem::replace(&mut out, Vec::with_capacity(CHUNK + 4096))))
                {
                    return Ok(None);
                }
            }
        }
        Ok((out.is_empty() || emit(Bytes::from(out))).then_some(pos))
    }
}

/// A standby's copy of the database. Not a [`Store`]: nothing but the feed writes to it.
pub struct Replica {
    db: redb::Database,
}

impl Replica {
    /// Opens (creating if needed) the copy at `path`.
    pub fn open(path: &Path) -> Result<Replica, StoreError> {
        let db = redb::Database::builder().set_cache_size(16 << 20).create(path).map_err(StoreError::io)?;
        let w = db.begin_write()?;
        for d in DEFS {
            w.open_table(d)?;
        }
        w.commit().map_err(StoreError::io)?;
        Ok(Replica { db })
    }

    /// Where this copy stands; `None` when it was never completed (or is a gateway's own database).
    pub fn position(&self) -> Result<Option<Position>, StoreError> {
        let t = self.db.begin_read()?.open_table(def(T::Meta))?;
        let Some(v) = t.get(META_REPLICA_POS)? else { return Ok(None) };
        let v = <[u8; 16]>::try_from(v.value()).map_err(|_| bad())?;
        let (epoch, seq) = v.split_at(8);
        let n = |b: &[u8]| b.iter().fold(0u64, |a, x| a << 8 | u64::from(*x));
        Ok(Some(Position { epoch: n(epoch), seq: n(seq) }))
    }

    /// Applies encoded operations in one transaction. With `pos` the commit is durable and records the position;
    /// without (rows of an unfinished dump) neither.
    pub fn apply(&self, ops: &[u8], pos: Option<Position>) -> Result<(), StoreError> {
        let mut w = self.db.begin_write()?;
        if pos.is_none() {
            w.set_durability(redb::Durability::None).map_err(StoreError::io)?;
        }
        let mut b = ops;
        while let Some((&[op, table], rest)) = b.split_first_chunk::<2>() {
            b = rest;
            let mut t = w.open_table(*DEFS.get(usize::from(table)).ok_or_else(bad)?)?;
            let k = part(&mut b)?;
            match op {
                PUT => {
                    t.insert(k, part(&mut b)?)?;
                }
                DEL => {
                    t.remove(k)?;
                }
                PURGE => {
                    let hi = part(&mut b)?;
                    t.retain_in(bounds(k, (!hi.is_empty()).then_some(hi)), |_, _| false)?;
                }
                _ => return Err(bad()),
            }
        }
        if !b.is_empty() {
            return Err(bad());
        }
        if let Some(p) = pos {
            let mut v = [0; 16];
            v[..8].copy_from_slice(&p.epoch.to_be_bytes());
            v[8..].copy_from_slice(&p.seq.to_be_bytes());
            w.open_table(def(T::Meta))?.insert(META_REPLICA_POS, &v[..])?;
        }
        w.commit().map_err(StoreError::io)
    }
}
