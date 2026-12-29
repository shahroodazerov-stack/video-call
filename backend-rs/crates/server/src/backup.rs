//! Online backups (`AETHER_BACKUP_DIR`): the gateway keeps serving while it copies itself.
//!
//! Each run writes, under the backup directory:
//!
//! * `snapshots/<UTC stamp>/aether.redb`: a consistent copy of the database ([`Store::snapshot_to`]), and
//!   `snapshots/<UTC stamp>/secrets/`: the generated secrets (phone pepper, JWT seed, signing keys). A snapshot is
//!   assembled under `snapshots/.<stamp>.partial` and renamed when complete, so a listed snapshot is always whole.
//! * `blobs/`: an incremental mirror of the blob store (media chunks are immutable; backup objects are replaced by
//!   rename), copying only files whose size or modification time changed.
//! * `trash/<UTC stamp>/`: mirror files the live store no longer has, kept until no retained snapshot is older than
//!   the run that retired them (an older snapshot may still reference them).
//!
//! The newest `AETHER_BACKUP_KEEP` snapshots are kept. The mirror is taken just after the snapshot, so it holds every
//! blob the snapshot references unless one was both created and deleted in between.
//!
//! Restore: `aether-server restore [stamp]` ([`restore`]) with the service stopped and an empty data directory.

use aether_store::Store;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Where a backup goes and what it copies.
#[derive(Debug, Clone)]
pub struct Plan {
    /// The backup directory.
    pub dir: PathBuf,
    /// The gateway's data directory (`secrets/` and `blobs/` are read from it).
    pub data_dir: PathBuf,
    /// Snapshots kept.
    pub keep: usize,
    /// `AETHER_BACKUP_KEY`: seals the database and secrets of each snapshot.
    pub key: Option<[u8; 32]>,
}

/// What one run did.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct Report {
    /// The snapshot directory written.
    pub snapshot: PathBuf,
    /// Database entries copied.
    pub entries: u64,
    /// Blob files copied into the mirror, and their bytes.
    pub blobs_copied: u64,
    pub blob_bytes: u64,
    /// Mirror files moved to the trash because the live store no longer has them.
    pub blobs_retired: u64,
    /// Snapshots deleted by retention.
    pub snapshots_pruned: usize,
}

const SNAPSHOTS: &str = "snapshots";
const MIRROR: &str = "blobs";
const TRASH: &str = "trash";
const DB_FILE: &str = "aether.redb";
const SEALED: &str = ".sealed";
/// The first backup runs this long after start-up (or one interval, if shorter), away from the start-up work.
const FIRST_RUN_AFTER: Duration = Duration::from_secs(300);

/// Outcome of the latest runs, for `/metrics`.
#[derive(Debug, Default)]
pub struct Status {
    /// Unix seconds of the last successful run (0 = none yet).
    pub last_success: AtomicI64,
    /// Duration of the last successful run.
    pub last_duration_ms: AtomicU64,
    /// Failed runs since start.
    pub failures: AtomicU64,
}

/// Runs a backup every `every` until the process exits. Failures are logged and retried at the next interval.
pub async fn run_periodically(store: Store, plan: Plan, every: Duration, status: Arc<Status>) {
    let start = tokio::time::Instant::now() + FIRST_RUN_AFTER.min(every);
    let mut tick = tokio::time::interval_at(start, every);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tick.tick().await;
        let started = std::time::Instant::now();
        let (store, plan) = (store.clone(), plan.clone());
        let now = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0);
        let result = tokio::task::spawn_blocking(move || run_once(&store, &plan, now)).await;
        let took_ms = started.elapsed().as_millis() as u64;
        if matches!(result, Ok(Ok(_))) {
            status.last_success.store(now, Ordering::Relaxed);
            status.last_duration_ms.store(took_ms, Ordering::Relaxed);
        } else {
            status.failures.fetch_add(1, Ordering::Relaxed);
        }
        match result {
            Ok(Ok(r)) => tracing::info!(
                snapshot = %r.snapshot.display(),
                entries = r.entries,
                blobs_copied = r.blobs_copied,
                blob_bytes = r.blob_bytes,
                blobs_retired = r.blobs_retired,
                snapshots_pruned = r.snapshots_pruned,
                took_ms,
                "backup: done"
            ),
            Ok(Err(e)) => tracing::error!(error = %e, "backup: failed"),
            Err(e) => tracing::error!(error = %e, "backup: task failed"),
        }
    }
}

/// One backup at `now` (unix seconds). Blocking.
pub fn run_once(store: &Store, plan: &Plan, now: i64) -> io::Result<Report> {
    let snapshots = plan.dir.join(SNAPSHOTS);
    create_private_dir(&snapshots)?;
    remove_partials(&snapshots)?;
    let name = stamp(now);
    let partial = snapshots.join(format!(".{name}.partial"));
    create_private_dir(&partial)?;
    // With a key, the plain copy is made next to the live database, so it never touches the backup disk.
    let plain = match plan.key {
        Some(_) => plan.data_dir.join(".snapshot.tmp"),
        None => partial.join(DB_FILE),
    };
    if plan.key.is_some() && plain.exists() {
        std::fs::remove_file(&plain)?;
    }
    let stats = store.snapshot_to(&plain).map_err(io::Error::other)?;
    if let Some(key) = &plan.key {
        let sealed = partial.join(format!("{DB_FILE}{SEALED}"));
        let done = crate::seal::seal(key, &format!("{name}/{DB_FILE}"), &plain, &sealed);
        std::fs::remove_file(&plain)?;
        done?;
    }
    let (from, to) = (plan.data_dir.join("secrets"), partial.join("secrets"));
    match &plan.key {
        None => copy_secrets(&from, &to)?,
        Some(key) => seal_secrets(key, &name, &from, &to)?,
    }
    let snapshot = snapshots.join(&name);
    if snapshot.exists() {
        std::fs::remove_dir_all(&snapshot)?;
    }
    std::fs::rename(&partial, &snapshot)?;
    sync_dir(&snapshots)?;

    let mut report = Report { snapshot, entries: stats.entries, ..Report::default() };
    let live = plan.data_dir.join("blobs");
    if live.is_dir() {
        let mirror = plan.dir.join(MIRROR);
        create_private_dir(&mirror)?;
        mirror_tree(&live, &mirror, &mut report)?;
        retire_tree(&live, &mirror, &plan.dir.join(TRASH).join(&name), &mut report)?;
    }
    report.snapshots_pruned = prune(&plan.dir, plan.keep.max(1))?;
    Ok(report)
}

/// What a restore put back.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Restored {
    /// The snapshot used.
    pub stamp: String,
    pub blobs: u64,
    /// Chunks of live media the restored database names, and how many of them are missing or have the wrong size.
    pub chunks: u64,
    pub missing: u64,
}

/// Rebuilds `data_dir` from the backup in `dir`: the snapshot `stamp` (the newest when `None`), its secrets and the
/// blobs it needs, then checks that every media chunk the database names is there. Refuses a data directory that
/// already holds a database. Blocking.
pub fn restore(dir: &Path, data_dir: &Path, stamp: Option<&str>, key: Option<&[u8; 32]>) -> io::Result<Restored> {
    let snapshots = dir.join(SNAPSHOTS);
    let stamp = match stamp {
        Some(s) => s.to_owned(),
        None => stamps(&snapshots)?.pop().ok_or_else(|| io::Error::other("no snapshot to restore"))?,
    };
    let snapshot = snapshots.join(&stamp);
    let sealed = snapshot.join(format!("{DB_FILE}{SEALED}"));
    if !is_stamp(&stamp) || !(snapshot.join(DB_FILE).is_file() || sealed.is_file()) {
        return Err(io::Error::other(format!("no snapshot {stamp:?} in {}", snapshots.display())));
    }
    let db = data_dir.join(DB_FILE);
    if db.exists() {
        return Err(io::Error::other(format!("{} exists: restore into an empty data directory", db.display())));
    }
    let key = if sealed.is_file() {
        Some(key.ok_or_else(|| io::Error::other("this snapshot is sealed: restore needs AETHER_BACKUP_KEY"))?)
    } else {
        None
    };
    create_private_dir(data_dir)?;
    let (from, to) = (snapshot.join("secrets"), data_dir.join("secrets"));
    match key {
        None => copy_secrets(&from, &to)?,
        Some(key) => open_secrets(key, &stamp, &from, &to)?,
    }
    let blobs = data_dir.join("blobs");
    create_private_dir(&blobs)?;
    // The mirror holds what was live at the last run. What this snapshot had and later runs retired is in their trash.
    let mut sources = vec![dir.join(MIRROR)];
    let trash = dir.join(TRASH);
    if trash.is_dir() {
        sources.extend(stamps(&trash)?.into_iter().filter(|t| *t >= stamp).map(|t| trash.join(t)));
    }
    let mut copied = 0;
    for source in sources.iter().filter(|s| s.is_dir()) {
        copied += copy_missing(source, &blobs)?;
    }
    // The database goes last: until it is there, a restore can simply be run again.
    let partial = data_dir.join(".aether.redb.partial");
    match key {
        None => {
            std::fs::copy(snapshot.join(DB_FILE), &partial)?;
            sync_file(&partial)?;
        }
        Some(key) => crate::seal::open(key, &format!("{stamp}/{DB_FILE}"), &sealed, &partial)?,
    }
    std::fs::rename(&partial, &db)?;
    sync_dir(data_dir)?;

    let store = Store::open(&db, Default::default(), aether_core::Clock::system()).map_err(io::Error::other)?;
    let (chunks, missing) = store
        .check_media(|key, size| std::fs::metadata(blobs.join(key)).is_ok_and(|m| m.len() == size))
        .map_err(io::Error::other)?;
    Ok(Restored { stamp, blobs: copied, chunks, missing })
}

/// Copies every file of `from` that `to` does not have; returns how many.
fn copy_missing(from: &Path, to: &Path) -> io::Result<u64> {
    let mut n = 0;
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        let dst = to.join(entry.file_name());
        if entry.file_type()?.is_dir() {
            create_private_dir(&dst)?;
            n += copy_missing(&entry.path(), &dst)?;
        } else if !dst.exists() && !entry.file_name().to_string_lossy().ends_with(".mirror-tmp") {
            let mut tmp = dst.as_os_str().to_owned();
            tmp.push(".mirror-tmp");
            std::fs::copy(entry.path(), &tmp)?;
            sync_file(Path::new(&tmp))?;
            std::fs::rename(&tmp, &dst)?;
            n += 1;
        }
    }
    Ok(n)
}

/// The stamped directories in `dir`, oldest first.
fn stamps(dir: &Path) -> io::Result<Vec<String>> {
    let mut names: Vec<String> = std::fs::read_dir(dir)?
        .filter_map(|e| e.ok())
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| is_stamp(n))
        .collect();
    names.sort();
    Ok(names)
}

/// `20261220T175501Z` for a unix time.
fn stamp(unix: i64) -> String {
    let (days, secs) = (unix.div_euclid(86_400), unix.rem_euclid(86_400));
    // Howard Hinnant's civil_from_days.
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!("{y:04}{m:02}{d:02}T{:02}{:02}{:02}Z", secs / 3600, secs / 60 % 60, secs % 60)
}

fn is_stamp(name: &str) -> bool {
    let b = name.as_bytes();
    b.len() == 16 && b[8] == b'T' && b[15] == b'Z' && b[..8].iter().chain(&b[9..15]).all(u8::is_ascii_digit)
}

fn create_private_dir(dir: &Path) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)
    }
    #[cfg(not(unix))]
    {
        std::fs::create_dir_all(dir)
    }
}

/// Flushes a regular file to disk with write access (Windows `FlushFileBuffers` rejects read-only handles).
fn sync_file(path: &Path) -> io::Result<()> {
    std::fs::OpenOptions::new().write(true).open(path)?.sync_all()
}

#[cfg(unix)]
fn sync_dir(dir: &Path) -> io::Result<()> {
    std::fs::File::open(dir)?.sync_all()
}

#[cfg(not(unix))]
fn sync_dir(_dir: &Path) -> io::Result<()> {
    Ok(())
}

/// Removes snapshots a crashed run left half-written.
fn remove_partials(snapshots: &Path) -> io::Result<()> {
    for entry in std::fs::read_dir(snapshots)? {
        let entry = entry?;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if name.starts_with('.') && name.ends_with(".partial") {
            std::fs::remove_dir_all(entry.path())?;
        }
    }
    Ok(())
}

fn copy_secrets(from: &Path, to: &Path) -> io::Result<()> {
    if !from.is_dir() {
        return Ok(());
    }
    create_private_dir(to)?;
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        if entry.file_type()?.is_file() {
            let dest = to.join(entry.file_name());
            std::fs::copy(entry.path(), &dest)?;
            sync_file(&dest)?;
        }
    }
    sync_dir(to)
}

fn seal_secrets(key: &[u8; 32], stamp: &str, from: &Path, to: &Path) -> io::Result<()> {
    if !from.is_dir() {
        return Ok(());
    }
    create_private_dir(to)?;
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if entry.file_type()?.is_file() && !name.contains('.') {
            let dest = to.join(format!("{name}{SEALED}"));
            crate::seal::seal(key, &format!("{stamp}/secrets/{name}"), &entry.path(), &dest)?;
        }
    }
    sync_dir(to)
}

fn open_secrets(key: &[u8; 32], stamp: &str, from: &Path, to: &Path) -> io::Result<()> {
    if !from.is_dir() {
        return Ok(());
    }
    create_private_dir(to)?;
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        if let Some(name) = entry.file_name().to_string_lossy().strip_suffix(SEALED) {
            crate::seal::open(key, &format!("{stamp}/secrets/{name}"), &entry.path(), &to.join(name))?;
        }
    }
    sync_dir(to)
}

/// Copies every file of `live` whose size or modification time differs from its mirror copy.
fn mirror_tree(live: &Path, mirror: &Path, report: &mut Report) -> io::Result<()> {
    for entry in std::fs::read_dir(live)? {
        let entry = entry?;
        let name = entry.file_name();
        // Objects being written are `.tmp-*` files renamed into place when complete.
        if name.to_string_lossy().starts_with(".tmp-") {
            continue;
        }
        let (src, dst) = (entry.path(), mirror.join(&name));
        let kind = entry.file_type()?;
        if kind.is_dir() {
            create_private_dir(&dst)?;
            mirror_tree(&src, &dst, report)?;
        } else if kind.is_file() {
            let meta = match entry.metadata() {
                Ok(m) => m,
                // Deleted since the directory was listed.
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e),
            };
            let modified = meta.modified()?;
            let current = std::fs::metadata(&dst)
                .ok()
                .is_some_and(|m| m.len() == meta.len() && m.modified().ok() == Some(modified));
            if current {
                continue;
            }
            let mut tmp = dst.as_os_str().to_owned();
            tmp.push(".mirror-tmp");
            let tmp = PathBuf::from(tmp);
            match std::fs::copy(&src, &tmp) {
                Ok(n) => report.blob_bytes += n,
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e),
            }
            {
                let file = std::fs::OpenOptions::new().write(true).open(&tmp)?;
                file.set_modified(modified)?;
                file.sync_all()?;
            }
            std::fs::rename(&tmp, &dst)?;
            report.blobs_copied += 1;
        }
    }
    Ok(())
}

/// Moves mirror files the live store no longer has into `trash` (same relative path).
fn retire_tree(live: &Path, mirror: &Path, trash: &Path, report: &mut Report) -> io::Result<()> {
    for entry in std::fs::read_dir(mirror)? {
        let entry = entry?;
        let name = entry.file_name();
        let (src, dst) = (live.join(&name), trash.join(&name));
        if entry.file_type()?.is_dir() {
            if src.is_dir() {
                retire_tree(&src, &entry.path(), &dst, report)?;
            } else {
                create_private_dir(trash)?;
                std::fs::rename(entry.path(), &dst)?;
                report.blobs_retired += count_files(&dst)?;
            }
        } else if name.to_string_lossy().ends_with(".mirror-tmp") {
            std::fs::remove_file(entry.path())?;
        } else if !src.exists() {
            create_private_dir(trash)?;
            std::fs::rename(entry.path(), &dst)?;
            report.blobs_retired += 1;
        }
    }
    Ok(())
}

fn count_files(dir: &Path) -> io::Result<u64> {
    let mut n = 0;
    for entry in std::fs::read_dir(dir)? {
        let entry = entry?;
        n += if entry.file_type()?.is_dir() { count_files(&entry.path())? } else { 1 };
    }
    Ok(n)
}

/// Keeps the newest `keep` snapshots, and the trash of runs no older than the oldest of them. Returns how many
/// snapshots were deleted.
fn prune(dir: &Path, keep: usize) -> io::Result<usize> {
    let snapshots = dir.join(SNAPSHOTS);
    let names = stamps(&snapshots)?;
    let excess = names.len().saturating_sub(keep);
    for name in &names[..excess] {
        std::fs::remove_dir_all(snapshots.join(name))?;
    }
    // Trash of run t holds blobs already gone when run t mirrored, so no snapshot from t onwards needs them; a
    // snapshot older than t might. Everything older than the oldest kept snapshot can go.
    let trash = dir.join(TRASH);
    if let (Some(oldest), true) = (names.get(excess), trash.is_dir()) {
        for entry in std::fs::read_dir(&trash)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if is_stamp(&name) && name.as_str() < oldest.as_str() {
                std::fs::remove_dir_all(entry.path())?;
            }
        }
    }
    Ok(excess)
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;
    use aether_core::Clock;

    fn write(path: &Path, bytes: &[u8]) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, bytes).unwrap();
    }

    fn files(dir: &Path) -> Vec<String> {
        let mut out = Vec::new();
        fn walk(base: &Path, dir: &Path, out: &mut Vec<String>) {
            for e in std::fs::read_dir(dir).unwrap() {
                let e = e.unwrap();
                if e.file_type().unwrap().is_dir() {
                    walk(base, &e.path(), out);
                } else {
                    out.push(e.path().strip_prefix(base).unwrap().to_string_lossy().replace('\\', "/"));
                }
            }
        }
        if dir.exists() {
            walk(dir, dir, &mut out);
        }
        out.sort();
        out
    }

    #[test]
    fn stamps_are_utc_and_sortable() {
        assert_eq!(stamp(0), "19700101T000000Z");
        assert_eq!(stamp(1_798_394_101), "20261227T175501Z");
        assert_eq!(stamp(951_782_400), "20000229T000000Z");
        assert!(is_stamp(&stamp(1_798_394_101)));
        assert!(!is_stamp(".20261218T175501Z.partial"));
        assert!(stamp(1_798_394_101) < stamp(1_798_394_102));
    }

    #[tokio::test]
    async fn runs_snapshot_mirror_retire_and_prune() {
        let tmp = tempfile::tempdir().unwrap();
        let data = tmp.path().join("data");
        let plan = Plan { dir: tmp.path().join("backup"), data_dir: data.clone(), keep: 2, key: None };
        std::fs::create_dir_all(&data).unwrap();
        let store = Store::open(&data.join("aether.redb"), Default::default(), Clock::manual(0)).unwrap();
        write(&data.join("secrets/jwt_seed"), b"seed");
        write(&data.join("blobs/media/A/0"), b"chunk a0");
        write(&data.join("blobs/media/A/1"), b"chunk a1");
        write(&data.join("blobs/backup/U/manifest"), b"v1");
        write(&data.join("blobs/media/A/.tmp-7"), b"half-written");

        let day = 86_400;
        let r1 = run_once(&store, &plan, 1_798_394_101).unwrap();
        assert_eq!(r1.blobs_copied, 3);
        assert!(r1.snapshot.join(DB_FILE).is_file());
        assert_eq!(std::fs::read(r1.snapshot.join("secrets/jwt_seed")).unwrap(), b"seed");
        assert_eq!(files(&plan.dir.join(MIRROR)), ["backup/U/manifest", "media/A/0", "media/A/1"]);
        assert_eq!(Store::open(&r1.snapshot.join(DB_FILE), Default::default(), Clock::manual(0)).map(|_| ()), Ok(()));

        // Unchanged files are not copied again; a replaced object is; a deleted one goes to this run's trash.
        std::fs::remove_file(data.join("blobs/media/A/1")).unwrap();
        write(&data.join("blobs/backup/U/manifest"), b"version 2");
        let r2 = run_once(&store, &plan, 1_798_394_101 + day).unwrap();
        assert_eq!((r2.blobs_copied, r2.blobs_retired), (1, 1));
        assert_eq!(std::fs::read(plan.dir.join("blobs/backup/U/manifest")).unwrap(), b"version 2");
        let trash2 = plan.dir.join(TRASH).join(stamp(1_798_394_101 + day));
        assert_eq!(files(&trash2), ["media/A/1"]);

        // A whole deleted media directory moves at once.
        std::fs::remove_dir_all(data.join("blobs/media/A")).unwrap();
        let r3 = run_once(&store, &plan, 1_798_394_101 + 2 * day).unwrap();
        assert_eq!((r3.blobs_copied, r3.blobs_retired, r3.snapshots_pruned), (0, 1, 1));
        assert_eq!(files(&plan.dir.join(MIRROR)), ["backup/U/manifest"]);
        // Snapshots 2 and 3 are kept; the trash of run 2 may still be needed by snapshot 2, run 3's by nothing older.
        assert_eq!(files(&plan.dir.join(TRASH)).len(), 2);

        let r4 = run_once(&store, &plan, 1_798_394_101 + 3 * day).unwrap();
        assert_eq!(r4.snapshots_pruned, 1);
        let kept: Vec<_> =
            std::fs::read_dir(plan.dir.join(SNAPSHOTS)).unwrap().map(|e| e.unwrap().file_name()).collect();
        assert_eq!(kept.len(), 2);
        assert_eq!(files(&plan.dir.join(TRASH)), [format!("{}/media/A/0", stamp(1_798_394_101 + 2 * day))]);
    }

    #[tokio::test]
    async fn a_crashed_run_leaves_no_listed_snapshot_and_is_cleaned_up() {
        let tmp = tempfile::tempdir().unwrap();
        let data = tmp.path().join("data");
        let plan = Plan { dir: tmp.path().join("backup"), data_dir: data.clone(), keep: 3, key: None };
        std::fs::create_dir_all(&data).unwrap();
        let store = Store::open(&data.join("aether.redb"), Default::default(), Clock::manual(0)).unwrap();
        write(&plan.dir.join("snapshots/.20261218T000000Z.partial/aether.redb"), b"torn");
        write(&plan.dir.join("blobs/media/B/0.mirror-tmp"), b"torn");
        write(&data.join("blobs/media/B/0"), b"ok");
        run_once(&store, &plan, 1_798_394_101).unwrap();
        let names: Vec<_> = std::fs::read_dir(plan.dir.join(SNAPSHOTS))
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        assert_eq!(names, [stamp(1_798_394_101)]);
        assert_eq!(files(&plan.dir.join(MIRROR)), ["media/B/0"]);
    }
}
