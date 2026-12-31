//! Lets phones outside the home reach this box, only after the operator turns it on in the dashboard: asks the
//! router (UPnP IGD) to forward the listener's port, and learns the home's public address for the connection code.
//! The choice is remembered in the data directory; the mappings are renewed while it is on and removed when it is
//! turned off.

use igd_next::aio::tokio::{Tokio, search_gateway};
use igd_next::{PortMappingProtocol, SearchOptions};
use serde::Serialize;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::path::PathBuf;
use std::sync::{OnceLock, PoisonError, RwLock};
use std::time::Duration;
use tokio::sync::watch;

/// How often the mapping and the public address are checked: home addresses and router reboots change both.
const RENEW_EVERY: Duration = Duration::from_secs(120);
/// Outlives a few missed renewals, and expires by itself if the laptop is switched off.
const LEASE_SECS: u32 = 900;
const NAME: &str = "Aether";

/// What the dashboard shows.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(tag = "state", content = "address", rename_all = "snake_case")]
pub enum Status {
    /// Not turned on: only the home network can connect.
    #[default]
    Off,
    Working,
    /// The router forwards the port; phones reach the box at this address.
    Open(Ipv4Addr),
    /// No router answered UPnP: the port has to be forwarded by hand.
    NoUpnp,
    /// The router has no public address of its own (carrier-grade NAT or a second router in front).
    NotPublic(Ipv4Addr),
    /// The router refused the mapping.
    Refused,
}

static SWITCH: OnceLock<watch::Sender<bool>> = OnceLock::new();
static STATUS: RwLock<Status> = RwLock::new(Status::Off);

pub fn status() -> Status {
    *STATUS.read().unwrap_or_else(PoisonError::into_inner)
}

fn set_status(status: Status) {
    *STATUS.write().unwrap_or_else(PoisonError::into_inner) = status;
}

/// Turns internet access on or off; `false` when this process has no listener to open.
pub fn switch(on: bool) -> bool {
    SWITCH.get().is_some_and(|s| s.send(on).is_ok())
}

/// Starts following the switch for the listener on `port`, on as it was left.
pub fn start(port: u16, data_dir: PathBuf) {
    let remembered = data_dir.join("internet-enabled");
    let (tx, rx) = watch::channel(remembered.exists());
    if SWITCH.set(tx).is_ok() {
        tokio::spawn(follow(port, remembered, rx));
    }
}

async fn follow(port: u16, remembered: PathBuf, mut rx: watch::Receiver<bool>) {
    let mut mapped = false;
    loop {
        let on = *rx.borrow_and_update();
        let saved = if on { std::fs::write(&remembered, b"") } else { std::fs::remove_file(&remembered) };
        if let Err(e) = saved
            && e.kind() != std::io::ErrorKind::NotFound
        {
            tracing::warn!(error = %e, "could not remember the internet access setting");
        }
        if on {
            if status() == Status::Off {
                set_status(Status::Working);
            }
            let now = open(port).await;
            if now != status() {
                tracing::info!(status = ?now, "internet access");
            }
            mapped |= matches!(now, Status::Open(_) | Status::NotPublic(_));
            set_status(now);
        } else {
            if std::mem::take(&mut mapped) {
                close(port).await;
            }
            set_status(Status::Off);
        }
        tokio::select! {
            changed = rx.changed() => if changed.is_err() { return },
            () = tokio::time::sleep(RENEW_EVERY) => {}
        }
    }
}

async fn gateway() -> Option<(igd_next::aio::Gateway<Tokio>, IpAddr)> {
    let mut options = SearchOptions::default();
    options.timeout = Some(Duration::from_secs(5));
    let gateway = search_gateway(options).await.ok()?;
    // The address of the interface that faces this router, which is where it must forward to.
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    socket.connect(gateway.addr).ok()?;
    let local = socket.local_addr().ok()?.ip();
    Some((gateway, local))
}

async fn open(port: u16) -> Status {
    let Some((gateway, local)) = gateway().await else { return Status::NoUpnp };
    let target = SocketAddr::new(local, port);
    for protocol in [PortMappingProtocol::TCP, PortMappingProtocol::UDP] {
        let mut added = gateway.add_port(protocol, port, target, LEASE_SECS, NAME).await;
        // Some routers only take mappings without an expiry.
        if added.is_err() {
            added = gateway.add_port(protocol, port, target, 0, NAME).await;
        }
        if let Err(e) = added {
            tracing::warn!(error = %e, ?protocol, port, "the router refused to forward the port");
            return Status::Refused;
        }
    }
    match gateway.get_external_ip().await {
        Ok(IpAddr::V4(ip)) if is_public(ip) => Status::Open(ip),
        Ok(IpAddr::V4(ip)) => Status::NotPublic(ip),
        _ => Status::Refused,
    }
}

async fn close(port: u16) {
    if let Some((gateway, _)) = gateway().await {
        for protocol in [PortMappingProtocol::TCP, PortMappingProtocol::UDP] {
            if let Err(e) = gateway.remove_port(protocol, port).await {
                tracing::warn!(error = %e, ?protocol, port, "could not remove the port forwarding");
            }
        }
    }
}

/// Whether an address can be reached from anywhere (not private, carrier-grade NAT, link-local or unset).
fn is_public(ip: Ipv4Addr) -> bool {
    let [a, b, ..] = ip.octets();
    !(ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_unspecified()
        || (a == 100 && (64..128).contains(&b)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn carrier_and_home_addresses_are_not_public() {
        for ip in ["10.1.2.3", "192.168.1.1", "100.64.0.1", "100.127.255.1", "169.254.1.1", "0.0.0.0"] {
            assert!(ip.parse().is_ok_and(|ip| !is_public(ip)), "{ip}");
        }
        for ip in ["24.48.0.1", "100.128.0.1"] {
            assert!(ip.parse().is_ok_and(is_public), "{ip}");
        }
    }
}
