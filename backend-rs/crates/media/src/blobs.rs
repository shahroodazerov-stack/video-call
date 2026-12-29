//! Blob storage on the local filesystem (the single-box replacement for the Go gateway's MinIO bucket).
//!
//! Keys keep Go's layout (`media/<ULID>/<index>`, `backup/<user ULID>/<name>`) so a bucket export maps 1:1. Every
//! write goes to a temporary file that is flushed to disk and renamed into place, so a reader never observes a
//! partial object and a crash leaves either the old or the new bytes. All file I/O runs on tokio's blocking pool.
//!
//! Backup names may nest (`manifest/2026` and `manifest/2026/01` can both exist, as in S3), so a backup object is
//! stored as one flat file per name with `/` mapped to `~` (a character names cannot contain); names longer than a
//! filesystem component allows go under `~long/` split in two.

use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

/// Blob store errors.
#[derive(Debug, thiserror::Error)]
pub enum BlobError {
    #[error("blob not found")]
    NotFound,
    #[error("blob too large")]
    TooLarge,
    #[error("invalid blob key")]
    InvalidKey,
    #[error("blob io: {0}")]
    Io(#[from] io::Error),
}

/// Told each key written, or removed (`true`); a removed directory's key ends in `/`.
pub type OnChange = Box<dyn Fn(String, bool) + Send + Sync>;

/// The filesystem blob store rooted at one directory.
pub struct Blobs {
    root: PathBuf,
    /// fsync each object before it becomes visible.
    sync: bool,
    tmp_seq: AtomicU64,
    on_change: std::sync::OnceLock<OnChange>,
}

const LONG_DIR: &str = "~long";
const MAX_COMPONENT: usize = 255;

fn key_ok(key: &str) -> bool {
    !key.is_empty()
        && key.split('/').all(|s| !s.is_empty() && s != "." && s != ".." && !s.starts_with(".tmp-"))
        && !key.contains('\0')
        && !key.contains('\\')
}

impl Blobs {
    /// A store under `root` (created if missing).
    pub fn open(root: impl Into<PathBuf>, sync: bool) -> io::Result<Blobs> {
        let root = root.into();
        std::fs::create_dir_all(&root)?;
        Ok(Blobs { root, sync, tmp_seq: AtomicU64::new(0), on_change: std::sync::OnceLock::new() })
    }

    /// Reports every later change to `f` (a standby copies the blobs too). Only the first call counts.
    pub fn on_change(&self, f: OnChange) {
        let _ = self.on_change.set(f);
    }

    fn changed(&self, path: &Path, removed: bool) {
        if let Some(f) = self.on_change.get()
            && let Some(key) = path.strip_prefix(&self.root).ok().and_then(Path::to_str)
        {
            #[cfg(windows)]
            let key = key.replace('\\', "/");
            #[cfg(not(windows))]
            let key = key.to_owned();
            f(key, removed);
        }
    }

    /// Removes a backup namespace with everything in it.
    pub fn remove_namespace(&self, ns: &Path) -> Result<(), BlobError> {
        match std::fs::remove_dir_all(ns) {
            Ok(()) => {
                self.changed(&ns.join(""), true);
                Ok(())
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e.into()),
        }
    }

    /// The root directory.
    pub fn root(&self) -> &Path {
        &self.root
    }

    /// Filesystem path of a media chunk key (`media/<ULID>/<i>`).
    pub fn path(&self, key: &str) -> Result<PathBuf, BlobError> {
        if !key_ok(key) {
            return Err(BlobError::InvalidKey);
        }
        Ok(self.root.join(key))
    }

    /// Directory of a backup namespace (`backup/<ULID>`).
    pub fn namespace_dir(&self, user: &str) -> PathBuf {
        self.root.join("backup").join(user)
    }

    /// Path of backup object `name` inside `ns` (name already validated: `[A-Za-z0-9._/-]`, no `..`).
    pub fn backup_path(ns: &Path, name: &str) -> PathBuf {
        let flat = name.replace('/', "~");
        if flat.len() <= MAX_COMPONENT {
            ns.join(flat)
        } else {
            let (a, b) = flat.split_at(flat.len() / 2);
            ns.join(LONG_DIR).join(a).join(b)
        }
    }

    fn tmp_path(&self, dir: &Path) -> PathBuf {
        let n = self.tmp_seq.fetch_add(1, Ordering::Relaxed);
        dir.join(format!(".tmp-{}-{n}", std::process::id()))
    }

    /// Writes `data` at `path` atomically (blocking).
    pub fn write_atomic(&self, path: &Path, data: &[u8]) -> Result<(), BlobError> {
        let dir = path.parent().ok_or(BlobError::InvalidKey)?;
        std::fs::create_dir_all(dir)?;
        let tmp = self.tmp_path(dir);
        let res = (|| {
            {
                let mut f = std::fs::File::create(&tmp)?;
                f.write_all(data)?;
                if self.sync {
                    f.sync_data()?;
                }
            }
            std::fs::rename(&tmp, path)
        })();
        if res.is_err() {
            let _ = std::fs::remove_file(&tmp);
        } else {
            self.changed(path, false);
        }
        Ok(res?)
    }

    /// A temporary file next to `path` for streamed writes; finish with [`Blobs::commit`].
    pub fn create_tmp(&self, path: &Path) -> Result<(std::fs::File, PathBuf), BlobError> {
        let dir = path.parent().ok_or(BlobError::InvalidKey)?;
        std::fs::create_dir_all(dir)?;
        let tmp = self.tmp_path(dir);
        Ok((std::fs::File::create(&tmp)?, tmp))
    }

    /// Makes a streamed temporary file visible at `path`.
    pub fn commit(&self, f: std::fs::File, tmp: &Path, path: &Path) -> Result<(), BlobError> {
        let res = (|| {
            if self.sync {
                f.sync_data()?;
            }
            drop(f);
            std::fs::rename(tmp, path)
        })();
        if res.is_err() {
            let _ = std::fs::remove_file(tmp);
        } else {
            self.changed(path, false);
        }
        Ok(res?)
    }

    /// Reads at most `cap` bytes (`TooLarge` beyond).
    pub fn read_capped(path: &Path, cap: u64) -> Result<Vec<u8>, BlobError> {
        use std::io::Read;
        let f = std::fs::File::open(path).map_err(not_found)?;
        let mut out = Vec::new();
        f.take(cap + 1).read_to_end(&mut out)?;
        if out.len() as u64 > cap {
            return Err(BlobError::TooLarge);
        }
        Ok(out)
    }

    /// Removes files (missing ones are fine) and prunes the emptied parent directories up to the root.
    pub fn remove_all(&self, paths: &[PathBuf]) -> Result<(), BlobError> {
        for p in paths {
            match std::fs::remove_file(p) {
                Ok(()) => self.changed(p, true),
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
        }
        let mut dirs: Vec<&Path> = paths.iter().filter_map(|p| p.parent()).collect();
        dirs.sort_unstable();
        dirs.dedup();
        for d in dirs {
            let mut d = d.to_path_buf();
            while d.starts_with(&self.root) && d != self.root {
                if std::fs::remove_dir(&d).is_err() {
                    break;
                }
                if !d.pop() {
                    break;
                }
            }
        }
        Ok(())
    }

    /// Backup object names in `ns`, sorted by bytes, starting with `prefix`, at most `max`.
    /// Total size of the backup objects in `ns` (in-progress temporary files excluded); 0 for a missing namespace.
    pub fn namespace_bytes(ns: &Path) -> Result<u64, BlobError> {
        fn walk(dir: &Path, depth: u8, total: &mut u64) -> io::Result<()> {
            let rd = match std::fs::read_dir(dir) {
                Ok(rd) => rd,
                Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
                Err(e) => return Err(e),
            };
            for ent in rd {
                let ent = ent?;
                if ent.file_name().to_str().is_some_and(|n| n.starts_with(".tmp-")) {
                    continue;
                }
                let ty = ent.file_type()?;
                if ty.is_dir() && depth < 2 {
                    walk(&ent.path(), depth + 1, total)?;
                } else if ty.is_file() {
                    *total = total.saturating_add(ent.metadata()?.len());
                }
            }
            Ok(())
        }
        let mut total = 0;
        walk(ns, 0, &mut total)?;
        Ok(total)
    }

    pub fn list_backup(ns: &Path, prefix: &str, max: usize) -> Result<Vec<String>, BlobError> {
        let mut names = Vec::new();
        let rd = match std::fs::read_dir(ns) {
            Ok(rd) => rd,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(names),
            Err(e) => return Err(e.into()),
        };
        for ent in rd {
            let ent = ent?;
            let file = ent.file_name();
            let Some(file) = file.to_str() else { continue };
            if file.starts_with(".tmp-") {
                continue;
            }
            if file == LONG_DIR {
                for a in std::fs::read_dir(ent.path())? {
                    let a = a?;
                    for b in std::fs::read_dir(a.path())? {
                        let b = b?;
                        let (Some(x), Some(y)) =
                            (a.file_name().to_str().map(str::to_owned), b.file_name().to_str().map(str::to_owned))
                        else {
                            continue;
                        };
                        if y.starts_with(".tmp-") {
                            continue;
                        }
                        names.push(format!("{x}{y}").replace('~', "/"));
                    }
                }
                continue;
            }
            names.push(file.replace('~', "/"));
        }
        names.retain(|n| n.starts_with(prefix));
        names.sort_unstable();
        names.truncate(max);
        Ok(names)
    }
}

fn not_found(e: io::Error) -> BlobError {
    if e.kind() == io::ErrorKind::NotFound { BlobError::NotFound } else { BlobError::Io(e) }
}

/// Runs blocking file work on tokio's blocking pool.
pub async fn blocking<T: Send + 'static>(
    f: impl FnOnce() -> Result<T, BlobError> + Send + 'static,
) -> Result<T, BlobError> {
    tokio::task::spawn_blocking(f).await.map_err(|e| BlobError::Io(io::Error::other(e)))?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nested_and_long_backup_names_coexist() {
        let dir = tempfile::tempdir().unwrap();
        let b = Blobs::open(dir.path(), false).unwrap();
        let ns = b.namespace_dir("U");
        let long = "a".repeat(256);
        for (name, body) in
            [("manifest/2026", &b"x"[..]), ("manifest/2026/01", b"yy"), ("latest", b""), (long.as_str(), b"z")]
        {
            b.write_atomic(&Blobs::backup_path(&ns, name), body).unwrap();
        }
        assert_eq!(Blobs::read_capped(&Blobs::backup_path(&ns, "manifest/2026/01"), 10).unwrap(), b"yy");
        assert_eq!(
            Blobs::list_backup(&ns, "", 10).unwrap(),
            vec![long.clone(), "latest".into(), "manifest/2026".into(), "manifest/2026/01".into()]
        );
        assert_eq!(Blobs::list_backup(&ns, "man", 1).unwrap(), vec!["manifest/2026".to_string()]);
        assert!(matches!(Blobs::read_capped(&Blobs::backup_path(&ns, long.as_str()), 0), Err(BlobError::TooLarge)));
        assert!(matches!(Blobs::read_capped(&ns.join("nope"), 1), Err(BlobError::NotFound)));
    }

    #[test]
    fn keys_cannot_escape_the_root() {
        let dir = tempfile::tempdir().unwrap();
        let b = Blobs::open(dir.path(), false).unwrap();
        for k in ["", "../x", "media/./1", "media//1", "a\\b", "/abs", "media/.tmp-1"] {
            assert!(b.path(k).is_err(), "{k:?}");
        }
        let p = b.path("media/01ARZ3NDEKTSV4RRFFQ69G5FAV/0").unwrap();
        b.write_atomic(&p, b"chunk").unwrap();
        b.remove_all(&[p]).unwrap();
        assert!(!dir.path().join("media").exists(), "emptied directories are pruned");
    }
}
