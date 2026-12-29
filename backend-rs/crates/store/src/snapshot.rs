//! Online snapshots: a consistent copy of the whole database written while the gateway keeps serving.
//!
//! Every table is read from one redb read transaction, an MVCC snapshot that never blocks the writer thread, and
//! copied into a fresh database file in bounded write transactions. The copy is written as `<dest>.partial`, made
//! durable and only then renamed to `<dest>`, so a crash or a full disk never leaves a file that looks finished. The
//! copy holds no free pages, so it is also the compacted form of the database.

use crate::error::StoreError;
use crate::store::Store;
use crate::tables::DEFS;
use redb::{ReadableTable, TableHandle};
use std::path::Path;

/// Key and value bytes copied per write transaction: bounds the copy's dirty pages in memory.
const BATCH_BYTES: usize = 8 << 20;
/// Page cache of the copy (it is written once, sequentially).
const COPY_CACHE_BYTES: usize = 4 << 20;

/// What a snapshot copied.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct SnapshotStats {
    /// Tables copied (every table, empty ones included).
    pub tables: usize,
    /// Entries copied.
    pub entries: u64,
    /// Key and value bytes copied.
    pub bytes: u64,
}

impl Store {
    /// Writes a consistent copy of the database to `dest` (replacing any file there) while the store keeps serving.
    ///
    /// Blocking and I/O bound: run it on a blocking thread. Fails without touching `dest` when the database holds a
    /// table this build does not know (a copy would silently drop it) or when writing the copy fails.
    pub fn snapshot_to(&self, dest: &Path) -> Result<SnapshotStats, StoreError> {
        let mut partial = dest.as_os_str().to_owned();
        partial.push(".partial");
        let partial = std::path::PathBuf::from(partial);
        let _ = std::fs::remove_file(&partial);
        let copied = self.copy_into(&partial).and_then(|stats| {
            std::fs::rename(&partial, dest).map_err(StoreError::io)?;
            #[cfg(unix)]
            if let Some(dir) = dest.parent().filter(|d| !d.as_os_str().is_empty()) {
                std::fs::File::open(dir).and_then(|d| d.sync_all()).map_err(StoreError::io)?;
            }
            Ok(stats)
        });
        if copied.is_err() {
            let _ = std::fs::remove_file(&partial);
        }
        copied
    }

    fn copy_into(&self, path: &Path) -> Result<SnapshotStats, StoreError> {
        let read = self.begin_read()?;
        for table in read.list_tables().map_err(StoreError::io)? {
            if !DEFS.iter().any(|d| d.name() == table.name()) {
                return Err(StoreError::Io(format!("snapshot: unknown table {:?}", table.name())));
            }
        }
        let mut builder = redb::Database::builder();
        builder.set_cache_size(COPY_CACHE_BYTES);
        let out = builder.create(path).map_err(StoreError::io)?;
        let begin = || -> Result<redb::WriteTransaction, StoreError> {
            let mut w = out.begin_write()?;
            // Intermediate batches need not be durable: the final commit below is, and the file is not in use yet.
            w.set_durability(redb::Durability::None).map_err(StoreError::io)?;
            Ok(w)
        };
        let mut stats = SnapshotStats::default();
        let mut wtx = begin()?;
        let mut pending = 0usize;
        for def in DEFS.iter() {
            let src = read.open_table(*def)?;
            let mut rows = src.iter()?;
            stats.tables += 1;
            loop {
                let mut full = false;
                {
                    let mut dst = wtx.open_table(*def)?;
                    for row in rows.by_ref() {
                        let (k, v) = row?;
                        let (k, v) = (k.value(), v.value());
                        dst.insert(k, v)?;
                        stats.entries += 1;
                        stats.bytes += (k.len() + v.len()) as u64;
                        pending += k.len() + v.len();
                        if pending >= BATCH_BYTES {
                            full = true;
                            break;
                        }
                    }
                }
                if !full {
                    break;
                }
                wtx.commit().map_err(StoreError::io)?;
                wtx = begin()?;
                pending = 0;
            }
        }
        wtx.set_durability(redb::Durability::Immediate).map_err(StoreError::io)?;
        wtx.commit().map_err(StoreError::io)?;
        drop(out);
        Ok(stats)
    }
}
