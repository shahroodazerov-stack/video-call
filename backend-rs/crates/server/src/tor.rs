//! Reaches the gateway through Tor as well, only after the operator turns it on in the dashboard: runs the Tor
//! program as a child with one onion service that forwards to the listener, and adds that address to the
//! connection code. An onion service needs no open router port and hides the home address from whoever uses it.
//!
//! The Tor program is not part of this binary: it is taken from `AETHER_TOR`, or from a `tor` folder beside the
//! executable (the layout of Tor's expert bundle). `AETHER_TOR_CONFIG` names extra settings, such as bridges.

use serde::Serialize;
use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::sync::{OnceLock, PoisonError, RwLock};
use std::time::Duration;
use tokio::sync::watch;

const CHECK_EVERY: Duration = Duration::from_secs(5);
/// Pause before starting Tor again after it ended by itself.
const RESTART_AFTER: Duration = Duration::from_secs(60);

/// What the dashboard shows.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    #[default]
    Off,
    /// Turned on, but there is no Tor program to run.
    Missing,
    Starting,
    Running,
    Failed,
}

static SWITCH: OnceLock<watch::Sender<bool>> = OnceLock::new();
static STATE: RwLock<(Status, Option<String>)> = RwLock::new((Status::Off, None));

pub fn status() -> Status {
    STATE.read().unwrap_or_else(PoisonError::into_inner).0
}

/// The onion host name, while Tor runs.
pub fn address() -> Option<String> {
    STATE.read().unwrap_or_else(PoisonError::into_inner).1.clone()
}

fn set(status: Status, address: Option<String>) {
    *STATE.write().unwrap_or_else(PoisonError::into_inner) = (status, address);
}

/// Turns the onion service on or off; `false` when this process cannot have one.
pub fn switch(on: bool) -> bool {
    SWITCH.get().is_some_and(|s| s.send(on).is_ok())
}

/// Starts following the switch for the listener on `port`, on as it was left. Files live in `dir`.
pub fn start(port: u16, dir: PathBuf) {
    let remembered = dir.join("enabled");
    let (tx, rx) = watch::channel(remembered.exists());
    if SWITCH.set(tx).is_ok() {
        tokio::spawn(follow(port, dir, remembered, rx));
    }
}

/// The Tor program to run, when there is one.
fn program() -> Option<PathBuf> {
    if let Some(named) = std::env::var_os("AETHER_TOR") {
        return Some(PathBuf::from(named)).filter(|p| p.is_file());
    }
    let beside = std::env::current_exe().ok()?.parent()?.join("tor");
    Some(beside.join(if cfg!(windows) { "tor.exe" } else { "tor" })).filter(|p| p.is_file())
}

/// A path as a quoted torrc value.
fn quoted(path: &Path) -> String {
    format!("\"{}\"", path.display().to_string().replace('\\', "\\\\").replace('"', "\\\""))
}

/// The settings of a Tor that only publishes the gateway: no proxy port, nothing relayed for others.
fn torrc(dir: &Path, port: u16, extra: Option<&Path>) -> String {
    let mut text = format!(
        "DataDirectory {}\nHiddenServiceDir {}\nHiddenServicePort {port} 127.0.0.1:{port}\nSocksPort 0\n\
         Log notice file {}\n",
        quoted(&dir.join("data")),
        quoted(&dir.join("service")),
        // `Log` takes the rest of its line as the path, quotes included.
        dir.join("tor.log").display(),
    );
    if let Some(extra) = extra {
        text.push_str(&format!("%include {}\n", quoted(extra)));
    }
    text
}

/// The service's host name, once Tor has written it.
fn hostname(dir: &Path) -> Option<String> {
    let name = std::fs::read_to_string(dir.join("service").join("hostname")).ok()?;
    let name = name.trim();
    name.strip_suffix(".onion").filter(|label| label.len() == 56)?;
    Some(name.to_owned())
}

fn spawn(program: &Path, port: u16, dir: &Path) -> std::io::Result<tokio::process::Child> {
    std::fs::create_dir_all(dir)?;
    // Tor refuses a service directory that others can read.
    #[cfg(unix)]
    std::fs::set_permissions(dir, std::os::unix::fs::PermissionsExt::from_mode(0o700))?;
    let extra: Option<OsString> = std::env::var_os("AETHER_TOR_CONFIG");
    let settings = dir.join("torrc");
    std::fs::write(&settings, torrc(dir, port, extra.as_deref().map(Path::new)))?;
    let mut command = tokio::process::Command::new(program);
    command
        .arg("-f")
        .arg(&settings)
        // Tor exits by itself if the gateway dies without stopping it.
        .args(["__OwningControllerProcess", &std::process::id().to_string()])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .kill_on_drop(true);
    command.spawn()
}

async fn follow(port: u16, dir: PathBuf, remembered: PathBuf, mut rx: watch::Receiver<bool>) {
    let mut child: Option<tokio::process::Child> = None;
    let mut ended: Option<tokio::time::Instant> = None;
    loop {
        let on = *rx.borrow_and_update();
        let saved = if on {
            std::fs::create_dir_all(&dir).and_then(|()| std::fs::write(&remembered, b""))
        } else {
            std::fs::remove_file(&remembered)
        };
        if let Err(e) = saved
            && e.kind() != std::io::ErrorKind::NotFound
        {
            tracing::warn!(error = %e, "could not remember the Tor setting");
        }
        if !on {
            child = None;
            ended = None;
            set(Status::Off, None);
        } else if let Some(running) = &mut child {
            if let Ok(Some(exit)) = running.try_wait() {
                tracing::warn!(%exit, "Tor stopped; see tor.log in the data folder");
                child = None;
                ended = Some(tokio::time::Instant::now());
                set(Status::Failed, None);
            } else if let Some(name) = hostname(&dir) {
                set(Status::Running, Some(name));
            }
        } else if ended.is_none_or(|at| at.elapsed() >= RESTART_AFTER) {
            match program() {
                None => set(Status::Missing, None),
                Some(program) => match spawn(&program, port, &dir) {
                    Ok(started) => {
                        child = Some(started);
                        set(Status::Starting, None);
                    }
                    Err(e) => {
                        tracing::warn!(error = %e, "could not start Tor");
                        ended = Some(tokio::time::Instant::now());
                        set(Status::Failed, None);
                    }
                },
            }
        }
        tokio::select! {
            changed = rx.changed() => {
                if changed.is_err() {
                    return;
                }
                ended = None;
            }
            () = tokio::time::sleep(CHECK_EVERY) => {}
        }
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn tor_publishes_only_the_gateway() {
        let text = torrc(Path::new("/data dir/tor"), 443, None);
        // The system's own separator, which a quoted value has to escape on Windows.
        let (quoted, plain) = if cfg!(windows) { (r"\\", "\\") } else { ("/", "/") };
        assert!(text.contains("HiddenServicePort 443 127.0.0.1:443\n"));
        assert!(text.contains("SocksPort 0\n"));
        assert!(text.contains(&format!("DataDirectory \"/data dir/tor{quoted}data\"\n")));
        assert!(text.contains(&format!("Log notice file /data dir/tor{plain}tor.log\n")));
        assert!(!text.contains("%include"));
        assert!(torrc(Path::new("d"), 1, Some(Path::new(r"C:\b.txt"))).ends_with("%include \"C:\\\\b.txt\"\n"));
    }

    #[test]
    fn only_a_whole_onion_name_is_accepted() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir(dir.path().join("service")).unwrap();
        let file = dir.path().join("service").join("hostname");
        assert_eq!(hostname(dir.path()), None);
        std::fs::write(&file, "abc.onion\n").unwrap();
        assert_eq!(hostname(dir.path()), None);
        let name = format!("{}.onion", "a".repeat(56));
        std::fs::write(&file, format!("{name}\n")).unwrap();
        assert_eq!(hostname(dir.path()), Some(name));
    }
}
