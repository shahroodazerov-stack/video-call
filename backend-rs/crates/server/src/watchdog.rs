//! systemd watchdog (`WatchdogSec=`): a gateway that hangs stops pinging and is restarted.
//!
//! The ping comes from a runtime task, so a deadlocked runtime goes quiet; so does a database writer that has work
//! queued and commits none of it.

use aether_store::Store;
use std::sync::OnceLock;

/// The open database, once there is one.
pub static STORE: OnceLock<Store> = OnceLock::new();

/// Pings the service manager for as long as the process is healthy; does nothing without `WatchdogSec=` (or off Linux).
#[cfg(target_os = "linux")]
pub async fn run() {
    use std::os::linux::net::SocketAddrExt;
    use std::os::unix::net::{SocketAddr, UnixDatagram};
    use std::time::Duration;

    let interval = std::env::var("WATCHDOG_USEC").ok().and_then(|v| v.parse().ok()).map(Duration::from_micros);
    let (Some(interval), Ok(path)) = (interval, std::env::var("NOTIFY_SOCKET")) else { return };
    let addr = match path.strip_prefix('@') {
        Some(name) => SocketAddr::from_abstract_name(name),
        None => SocketAddr::from_pathname(&path),
    };
    let (Ok(addr), Ok(socket)) = (addr, UnixDatagram::unbound()) else {
        tracing::error!("watchdog: NOTIFY_SOCKET is not usable");
        return;
    };
    let mut tick = tokio::time::interval(interval / 2);
    let mut commits = 0;
    loop {
        tick.tick().await;
        if let Some(s) = STORE.get().map(Store::stats) {
            let stuck = s.queue_depth > 0 && s.commits == commits;
            commits = s.commits;
            if stuck {
                tracing::error!(queued = s.queue_depth, "watchdog: the database writer has stalled");
                continue;
            }
        }
        if let Err(e) = socket.send_to_addr(b"WATCHDOG=1", &addr) {
            tracing::warn!(error = %e, "watchdog: cannot ping the service manager");
        }
    }
}

/// Non-Linux platforms do not have systemd `NOTIFY_SOCKET`; no-op with zero idle wakeups.
#[cfg(not(target_os = "linux"))]
pub async fn run() {}
