//! The connection code a phone scans from the operator dashboard: this box's addresses on the local network and
//! the SHA-256 of its certificate's public key, so the app can trust a self-signed certificate and nothing else.
//!
//! `aether-server:v1/<base64url pin>[.<access key>]/<ip:port>[,<ip:port>…]` (the key on a private gateway)

use aether_core::http::{Response, full};
use aether_core::router::Router;
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use http::StatusCode;
use std::fmt::Write as _;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::sync::OnceLock;

/// What the listener serves, recorded once it is bound.
static LISTENER: OnceLock<Listener> = OnceLock::new();

/// A code longer than this makes a QR code that phones struggle to read off a laptop screen.
const MAX_ADDRESSES: usize = 4;

#[derive(Debug, Clone)]
struct Listener {
    bound: IpAddr,
    port: u16,
    pin: [u8; 32],
    key: Option<String>,
}

/// Makes the connection code available to the dashboard.
pub fn publish(bound: IpAddr, port: u16, pin: [u8; 32], key: Option<String>) {
    let _ = LISTENER.set(Listener { bound, port, pin, key });
}

/// The port phones connect to, once it is being served.
pub fn port() -> Option<u16> {
    LISTENER.get().map(|l| l.port)
}

/// The code for the addresses the box has right now; `None` when nothing but itself can reach it.
pub fn current_code() -> Option<String> {
    let listener = LISTENER.get()?;
    let mut addresses = if listener.bound.is_unspecified() { lan_addresses() } else { vec![listener.bound] };
    if let crate::internet::Status::Open(public) = crate::internet::status() {
        addresses.insert(0, IpAddr::V4(public));
    }
    let onion = crate::tor::address();
    code(&addresses, onion.as_deref(), listener.port, &listener.pin, listener.key.as_deref())
}

/// A phone that lost the box after its address changed asks again over Tor. Only a private gateway has this route,
/// so whoever can read it already holds the key in it.
pub fn route(router: &mut Router) {
    router.route("GET /v1/gateway/code", |_, _| async {
        match current_code() {
            Some(code) => Response::new(full(code)),
            None => {
                let mut r = Response::new(full(""));
                *r.status_mut() = StatusCode::NOT_FOUND;
                r
            }
        }
    });
}

fn code(addresses: &[IpAddr], onion: Option<&str>, port: u16, pin: &[u8; 32], key: Option<&str>) -> Option<String> {
    let mut list: Vec<String> = addresses
        .iter()
        .filter(|a| !a.is_loopback() && !a.is_unspecified())
        .take(MAX_ADDRESSES)
        .map(|a| std::net::SocketAddr::new(*a, port).to_string())
        .collect();
    list.extend(onion.map(|host| format!("{host}:{port}")));
    let key = key.map(|k| format!(".{k}")).unwrap_or_default();
    (!list.is_empty()).then(|| format!("aether-server:v1/{}{key}/{}", URL_SAFE_NO_PAD.encode(pin), list.join(",")))
}

/// The address the built-in relay of a private gateway hands out: this box's own.
pub fn relay_ip() -> IpAddr {
    lan_addresses().first().copied().unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST))
}

/// Private IPv4 addresses of every interface, the one carrying the default route first. A laptop also has virtual
/// adapters (Hyper-V, WSL, VPNs), so the phone is given all of them and uses the one that answers.
fn lan_addresses() -> Vec<IpAddr> {
    let default_route = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))
        .and_then(|s| {
            // Connecting a UDP socket only picks a route; nothing is sent.
            s.connect((Ipv4Addr::new(192, 0, 2, 1), 9))?;
            s.local_addr()
        })
        .ok()
        .map(|a| a.ip());
    let interfaces = if_addrs::get_if_addrs().unwrap_or_default();
    order(interfaces.iter().map(|i| i.ip()), default_route)
}

fn order(all: impl Iterator<Item = IpAddr>, default_route: Option<IpAddr>) -> Vec<IpAddr> {
    let mut found: Vec<IpAddr> = all.filter(|a| matches!(a, IpAddr::V4(v4) if v4.is_private())).collect();
    // Home routers hand out 192.168/16; 172.16/12 is mostly virtual adapters.
    found.sort_by_key(|a| {
        let home = matches!(a, IpAddr::V4(v4) if v4.octets()[0] == 192);
        (Some(*a) != default_route, !home, *a)
    });
    found.dedup();
    found
}

/// The code as an SVG QR code with its quiet zone.
pub fn qr_svg(text: &str) -> Option<String> {
    const BORDER: i32 = 4;
    let qr = qrcodegen::QrCode::encode_text(text, qrcodegen::QrCodeEcc::Medium).ok()?;
    let side = qr.size() + BORDER * 2;
    let mut path = String::new();
    for y in 0..qr.size() {
        for x in 0..qr.size() {
            if qr.get_module(x, y) {
                let _ = write!(path, "M{},{}h1v1h-1z", x + BORDER, y + BORDER);
            }
        }
    }
    Some(format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 {side} {side}\" shape-rendering=\"crispEdges\">\
         <rect width=\"100%\" height=\"100%\" fill=\"#fff\"/><path d=\"{path}\" fill=\"#000\"/></svg>"
    ))
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn the_code_lists_reachable_addresses_and_the_pin() {
        let ips: [IpAddr; 2] = ["127.0.0.1".parse().unwrap(), "192.168.1.23".parse().unwrap()];
        let text = code(&ips, None, 8443, &[0xfb; 32], None).unwrap();
        assert_eq!(text, format!("aether-server:v1/{}/192.168.1.23:8443", URL_SAFE_NO_PAD.encode([0xfb; 32])));
        assert_eq!(code(&ips[..1], None, 8443, &[0; 32], None), None);
        assert!(code(&ips, None, 443, &[0; 32], Some("k-_1")).unwrap().contains(".k-_1/192.168.1.23:443"));
        let with_onion = code(&ips, Some("abc.onion"), 443, &[0; 32], None).unwrap();
        assert!(with_onion.ends_with("/192.168.1.23:443,abc.onion:443"));
        assert!(qr_svg(&text).unwrap().starts_with("<svg"));
    }

    #[test]
    fn the_default_route_comes_first_and_public_addresses_are_left_out() {
        let ip = |s: &str| s.parse::<IpAddr>().unwrap();
        let all = [ip("172.20.0.1"), ip("192.168.56.1"), ip("5.112.10.20"), ip("10.0.0.7")];
        let ordered = order(all.into_iter(), Some(ip("10.0.0.7")));
        assert_eq!(ordered, vec![ip("10.0.0.7"), ip("192.168.56.1"), ip("172.20.0.1")]);
    }
}
