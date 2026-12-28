//! The relay (contract 03): long-lived device sessions over WebSocket (`GET /v1/relay/ws`) or a length-prefixed
//! duplex stream (`POST /v1/relay/stream`), routing end-to-end encrypted envelopes, receipts, typing and call
//! signals between devices, with the embedded store's mailbox for offline devices.
//!
//! Resource model, sized for one 4-core box holding tens of thousands of mostly idle phones:
//! * **one task per session**: the read loop, live deliveries and the initial mailbox drain are multiplexed by a
//!   `select!` over cancel-safe sources, so an idle session is a parked future, a small read buffer and a bus
//!   channel — no per-session threads, no extra tasks, no timers;
//! * routed messages are forwarded by rewriting their protobuf bytes (no decode/re-encode, unknown fields kept);
//! * one serialized frame (`Bytes`) is shared by every recipient device, the mailbox rows and the bus.

mod budget;
mod bus;
mod calls;
mod conn;
mod pb;
mod session;
#[cfg(test)]
mod tests;
pub mod ws;

pub use budget::SendLimits;

use aether_codec::Codec;
use aether_core::http::{ApiError, Request, Response, boxed, text};
use aether_core::{Authenticator, Clock, Principal, Router, Ulid};
use aether_store::Store;
use http::StatusCode;
use http::header::{self, HeaderValue};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;
use tokio::sync::watch;

pub use bus::{Bus, Delivery, REVOKE_MARKER};
pub use conn::MAX_FRAME;

/// The stream transport's content type.
pub const STREAM_CONTENT_TYPE: &str = "application/vnd.aether.frames";

/// TURN REST credentials handed out over call signalling (coturn `use-auth-secret`).
#[derive(Debug, Clone, Default)]
pub struct TurnConfig {
    pub secret: Vec<u8>,
    pub uris: Vec<String>,
    pub ttl: Duration,
}

impl TurnConfig {
    fn enabled(&self) -> bool {
        !self.secret.is_empty() && !self.uris.is_empty()
    }
}

/// Wakes devices that have no live session (push notifications without content). Implementations must not block.
pub trait Waker: Send + Sync {
    /// A message was stored for `(user, device)` while it had no session.
    fn wake(&self, user: Ulid, device: u8, endpoint: &aether_store::PushEndpoint);
    /// The device connected: forget pending wake-ups.
    fn cancel(&self, user: Ulid, device: u8);
}

/// The relay service.
pub struct Relay {
    store: Store,
    authn: Authenticator,
    clock: Clock,
    codec: &'static Codec,
    bus: Arc<Bus>,
    turn: TurnConfig,
    online: AtomicUsize,
    stop: watch::Sender<bool>,
    waker: std::sync::OnceLock<Arc<dyn Waker>>,
    send_limits: std::sync::OnceLock<SendLimits>,
    parked: budget::Parked,
    rate_limited: std::sync::atomic::AtomicU64,
    restart_spread_ms: std::sync::atomic::AtomicU32,
    liveness: std::sync::OnceLock<Liveness>,
}

/// How long a silent session is believed. A phone that lost its network leaves a connection that looks open for as
/// long as TCP keeps retrying, and everything published to it would wait there without a push.
#[derive(Debug, Clone, Copy)]
pub struct Liveness {
    /// A session that sent nothing (not even a heartbeat) for this long is closed.
    pub idle: Duration,
    /// A device that shows no sign of life this long after a stored delivery gets a push wake-up as well.
    pub ack_wait: Duration,
    /// A write the peer does not take within this time ends the session.
    pub write: Duration,
}

impl Default for Liveness {
    fn default() -> Self {
        // The app's longest heartbeat is 110 s (2G or Doze); three of them may go missing.
        Liveness { idle: Duration::from_secs(330), ack_wait: Duration::from_secs(20), write: Duration::from_secs(120) }
    }
}

/// Default window over which phones spread their reconnects after a restart (`ServerError.SERVER_RESTARTING`).
pub const DEFAULT_RESTART_SPREAD_MS: u32 = 30_000;

impl Relay {
    pub fn new(store: Store, authn: Authenticator, clock: Clock, turn: TurnConfig) -> Arc<Relay> {
        Arc::new(Relay {
            store,
            authn,
            clock,
            codec: Codec::shared(),
            bus: Arc::new(Bus::default()),
            turn,
            online: AtomicUsize::new(0),
            waker: std::sync::OnceLock::new(),
            stop: watch::channel(false).0,
            send_limits: std::sync::OnceLock::new(),
            parked: budget::Parked::default(),
            rate_limited: std::sync::atomic::AtomicU64::new(0),
            restart_spread_ms: std::sync::atomic::AtomicU32::new(DEFAULT_RESTART_SPREAD_MS),
            liveness: std::sync::OnceLock::new(),
        })
    }

    /// Installs the push waker (once; later calls are ignored).
    pub fn set_waker(&self, w: Arc<dyn Waker>) {
        let _ = self.waker.set(w);
    }

    /// Sets the per-device send budget (once; later calls are ignored). Default: [`SendLimits::default`].
    pub fn set_send_limits(&self, limits: SendLimits) {
        let _ = self.send_limits.set(limits);
    }

    /// Sets the liveness limits (once; later calls are ignored). Default: [`Liveness::default`].
    pub fn set_liveness(&self, l: Liveness) {
        let _ = self.liveness.set(l);
    }

    pub(crate) fn liveness(&self) -> Liveness {
        self.liveness.get().copied().unwrap_or_default()
    }

    /// Sets the reconnect spread announced to every session on [`Relay::shutdown`] (0: reconnect at once).
    pub fn set_restart_spread_ms(&self, ms: u32) {
        self.restart_spread_ms.store(ms, std::sync::atomic::Ordering::Relaxed);
    }

    pub(crate) fn restart_spread_ms(&self) -> u32 {
        self.restart_spread_ms.load(std::sync::atomic::Ordering::Relaxed)
    }

    pub(crate) fn send_limits(&self) -> SendLimits {
        self.send_limits.get().copied().unwrap_or_default()
    }

    /// Frames refused because a device's send budget was spent, since start.
    pub fn rate_limited(&self) -> u64 {
        self.rate_limited.load(Ordering::Relaxed)
    }

    pub(crate) fn count_rate_limited(&self) {
        self.rate_limited.fetch_add(1, Ordering::Relaxed);
    }

    /// Sessions currently running.
    pub fn online(&self) -> usize {
        self.online.load(Ordering::Relaxed)
    }

    /// The live bus.
    pub fn bus(&self) -> &Arc<Bus> {
        &self.bus
    }

    /// Ends every session (close 1000 "session closed") and cancels scheduled deliveries; for shutdown.
    pub fn shutdown(&self) {
        self.stop.send_replace(true);
    }

    /// Ends the live sessions of `user`'s `devices` (account deletion §10, device removal, a new registration).
    pub fn revoke_sessions(&self, user: Ulid, devices: &[u8]) {
        for &dev in devices {
            self.bus.revoke(user, dev);
        }
    }

    fn authenticate(&self, req: &Request) -> Result<Principal, Response> {
        self.authn.require(req).map_err(ApiError::into_response)
    }

    /// Authenticates `req` and subscribes its device. The token is checked again once the subscription exists: a
    /// registration that replaced the device in between either fails that check or finds the session to revoke.
    fn admit(&self, req: &Request) -> Result<(Principal, bus::Subscription), Response> {
        let p = self.authenticate(req)?;
        let transport = req.extensions().get::<aether_core::http::DedicatedRelay>().cloned();
        let mut live = self.bus.subscribe_transport(p.user_id, p.device_id, transport);
        live.slow_path |= req.extensions().get::<aether_core::http::DelayedRelayHandshake>().is_some();
        self.authenticate(req)?;
        Ok((p, live))
    }

    async fn serve_ws(self: Arc<Self>, mut req: Request) -> Response {
        let (p, live) = match self.admit(&req) {
            Ok(a) => a,
            Err(r) => return r,
        };
        let accept = match ws::check_handshake(req.method(), req.version(), req.headers()) {
            Ok(a) => a,
            Err(refusal) => {
                let mut r = text(refusal.status, &refusal.message);
                for (k, v) in refusal.headers {
                    r.headers_mut().insert(k, v);
                }
                return r;
            }
        };
        let on_upgrade = hyper::upgrade::on(&mut req);
        let relay = self;
        tokio::spawn(async move {
            if let Ok(upgraded) = on_upgrade.await {
                relay.run(p, live, conn::Conn::websocket(upgraded)).await;
            }
        });
        let mut r = http::Response::new(aether_core::http::empty());
        *r.status_mut() = StatusCode::SWITCHING_PROTOCOLS;
        let h = r.headers_mut();
        h.insert(header::UPGRADE, HeaderValue::from_static("websocket"));
        h.insert(header::CONNECTION, HeaderValue::from_static("Upgrade"));
        if let Ok(v) = HeaderValue::from_str(&accept.accept) {
            h.insert(header::SEC_WEBSOCKET_ACCEPT, v);
        }
        if let Some(p) = accept.protocol {
            h.insert(header::SEC_WEBSOCKET_PROTOCOL, p);
        }
        r
    }

    async fn serve_stream(self: Arc<Self>, req: Request) -> Response {
        let (p, live) = match self.admit(&req) {
            Ok(a) => a,
            Err(r) => return r,
        };
        let (conn, body) = conn::Conn::stream(req);
        tokio::spawn(self.run(p, live, conn));
        // Returned at once so the 200 headers go out before any frame (Cronet waits for them, G-16).
        let mut r = http::Response::new(boxed(body));
        let h = r.headers_mut();
        h.insert(header::CONTENT_TYPE, HeaderValue::from_static(STREAM_CONTENT_TYPE));
        h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        r
    }

    async fn run(self: Arc<Self>, p: Principal, live: bus::Subscription, conn: conn::Conn) {
        self.online.fetch_add(1, Ordering::Relaxed);
        session::run(&self, p, live, conn).await;
        self.online.fetch_sub(1, Ordering::Relaxed);
    }
}

impl aether_auth::SessionRevoker for Relay {
    fn revoke(&self, user: Ulid, devices: &[u8]) {
        self.revoke_sessions(user, devices);
    }
}

/// Registers the relay's routes.
pub fn routes(relay: &Arc<Relay>, router: &mut Router) {
    let r = relay.clone();
    router.route("GET /v1/relay/ws", move |req, _| r.clone().serve_ws(req));
    let r = relay.clone();
    router.route("POST /v1/relay/stream", move |req, _| r.clone().serve_stream(req));
}
