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
pub mod compact;
mod conn;
mod pb;
mod session;
#[cfg(test)]
mod tests;
pub mod ws;

pub use budget::SendLimits;

use aether_codec::Codec;
use aether_core::b64;
use aether_core::http::{ApiError, Request, Response, boxed, protobuf, read_body, text};
use aether_core::{Authenticator, Clock, Principal, Router, Ulid};
use aether_proto::Message;
use aether_proto::wire;
use aether_store::Store;
use http::StatusCode;
use http::header::{self, HeaderValue};
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;
use subtle::ConstantTimeEq;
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

    /// Signal-style unauthenticated sealed-sender submission (`POST /v1/messages/sealed`).
    ///
    /// Rejects any `Authorization` header so the gateway never learns who sent the message.
    /// Delivery spam is prevented via a per-recipient salted delivery access key (`x-aether-delivery-key`),
    /// verified in constant time. The envelope must be `UNIDENTIFIED_SENDER` with empty sender fields.
    async fn serve_unauth_sealed(self: Arc<Self>, req: Request) -> Response {
        let (parts, req_body) = req.into_parts();
        if parts.headers.contains_key(header::AUTHORIZATION) {
            return ApiError::new(
                StatusCode::BAD_REQUEST,
                "sealed_rejects_auth",
                "unauthenticated endpoint rejects Authorization",
            )
            .into_response();
        }
        let provided_key = match parts
            .headers
            .get("x-aether-delivery-key")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| b64::decode_url(s.trim()).ok())
        {
            Some(k) if (16..=64).contains(&k.len()) => k,
            _ => {
                return ApiError::new(
                    StatusCode::UNAUTHORIZED,
                    "unauthorized",
                    "missing or invalid delivery access key",
                )
                .into_response();
            }
        };
        let body = match read_body(&parts.headers, req_body, MAX_FRAME).await {
            Ok(b) => b,
            Err(_) => return ApiError::invalid("sealed body unreadable or too large").into_response(),
        };
        let Ok(m) = wire::EncryptedMessage::decode(body.as_ref()) else {
            return ApiError::invalid("malformed EncryptedMessage").into_response();
        };
        if m.r#type != session::TYPE_UNIDENTIFIED_SENDER
            || !m.sender_user.is_empty()
            || m.sender_device != 0
            || !m.fanout_recipients.is_empty()
            || m.id.len() != 16
            || m.recipient.len() != 16
            || m.ciphertext.is_empty()
            || m.ciphertext.len() > session::MAX_CIPHERTEXT
            || m.recipient_device > session::MAX_DEVICE
        {
            return ApiError::invalid("sealed envelope constraints violated").into_response();
        }
        let mut rec_bytes = [0u8; 16];
        rec_bytes.copy_from_slice(&m.recipient);
        let recipient = Ulid(rec_bytes);
        let mut id_bytes = [0u8; 16];
        id_bytes.copy_from_slice(&m.id);
        let id = Ulid(id_bytes);

        let stored = match self.store.get_delivery_key(recipient) {
            Ok(Some(v)) => v,
            Ok(None) => {
                return ApiError::new(
                    StatusCode::UNAUTHORIZED,
                    "unauthorized",
                    "recipient has no delivery access key",
                )
                .into_response();
            }
            Err(_) => return ApiError::internal().into_response(),
        };
        let mut hasher = Sha256::new();
        hasher.update(&stored[..16]);
        hasher.update(&provided_key);
        let digest = hasher.finalize();
        if !bool::from(digest.as_slice().ct_eq(&stored[16..48])) {
            return ApiError::new(StatusCode::UNAUTHORIZED, "unauthorized", "invalid delivery access key")
                .into_response();
        }

        let now = self.clock.now_ms();
        let Some(expires_at) = session::expiry_of(m.expires_at, now) else {
            return ApiError::invalid("envelope already expired").into_response();
        };
        let devices = match self.devices_of(recipient, m.recipient_device as u8, None) {
            Ok(d) if !d.is_empty() => d,
            Ok(_) => return ApiError::not_found().into_response(),
            Err(_) => return ApiError::internal().into_response(),
        };
        let frame = session::deliver_frame(Some(&body), &m, &[2, 3, 8], None, now as u64);
        let deliver_at = if m.deliver_at > 0 { m.deliver_at as i64 } else { 0 };
        let (msg_id, deliver_at) =
            if m.flags & session::FLAG_EPHEMERAL != 0 { (Ulid([0; 16]), 0) } else { (id, deliver_at) };
        let (live, queued) = match self.route(recipient, &devices, msg_id, frame, deliver_at, expires_at).await {
            Ok(Some(counts)) => counts,
            Ok(None) => {
                return ApiError::new(StatusCode::TOO_MANY_REQUESTS, "mailbox_full", "recipient mailbox full")
                    .into_response();
            }
            Err(_) => return ApiError::internal().into_response(),
        };
        let registered = match m.recipient_device {
            0 => 0,
            _ => self.devices_of(recipient, 0, None).map_or(0, |d| d.len() as u32),
        };
        let receipt = wire::ServerReceipt {
            message_id: m.id,
            server_ts: now as u64,
            delivered_devices: live,
            queued_devices: queued,
            recipient_devices: registered,
        };
        protobuf(StatusCode::ACCEPTED, receipt.encode_to_vec())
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
    let r = relay.clone();
    router.route("POST /v1/messages/sealed", move |req, _| r.clone().serve_unauth_sealed(req));
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod sealed_sender_tests {
    use super::*;
    use aether_core::http::full;
    use aether_store::{Device, Registration, User};
    use bytes::Bytes;
    use http_body_util::BodyExt;

    #[tokio::test]
    async fn unauth_sealed_rejects_authorization_verifies_key_and_strips_sender() {
        let clock = Clock::manual(1_750_000_000_000);
        let store = Store::open_temporary(clock.clone()).unwrap();
        let recipient = Ulid::new();
        let reg = Registration {
            user: User {
                id: recipient,
                phone_hash: None,
                passkey_credential_id: None,
                passkey_public_key: None,
                passkey_sign_count: 0,
                registration_lock: None,
                created_at: 0,
            },
            identity_key: vec![1u8; 32],
            identity_agreement: None,
            primary: Device {
                user_id: recipient,
                device_id: 1,
                auth_key: vec![2u8; 32],
                registration_id: 42,
                encrypted_name: b"phone".to_vec(),
                created_at: 0,
                last_seen_at: 0,
                push: None,
            },
        };
        store.register_anonymous(reg).await.unwrap();

        let access_key = b"iran-stealth-delivery-key-32byte";
        let salt = [0x5Au8; 16];
        let mut h = Sha256::new();
        h.update(salt);
        h.update(access_key);
        let digest = h.finalize();
        let mut stored = [0u8; 48];
        stored[..16].copy_from_slice(&salt);
        stored[16..].copy_from_slice(&digest);
        store.set_delivery_key(recipient, stored).await.unwrap();

        let tokens = Arc::new(aether_core::Tokens::new(&[3; 32], "t", Duration::from_secs(60), clock.clone()));
        let authn = Authenticator::new(tokens, Arc::new(store.clone()));
        let relay = Relay::new(store.clone(), authn, clock.clone(), TurnConfig::default());
        let mut router = Router::new();
        routes(&relay, &mut router);

        let msg_id = Ulid::new();
        let env = wire::EncryptedMessage {
            id: Bytes::copy_from_slice(&msg_id.0),
            recipient: Bytes::copy_from_slice(&recipient.0),
            recipient_device: 1,
            r#type: session::TYPE_UNIDENTIFIED_SENDER,
            ciphertext: Bytes::from_static(b"sealed-sender-pqxdh-ciphertext"),
            ..Default::default()
        };
        let env_bytes = env.encode_to_vec();
        let key_b64 = b64::encode_url(access_key);

        // 1. Rejects any Authorization header (400).
        let req_with_auth = http::Request::builder()
            .method("POST")
            .uri("/v1/messages/sealed")
            .header("authorization", "Bearer leak-me")
            .header("x-aether-delivery-key", &key_b64)
            .body(full(Bytes::from(env_bytes.clone())))
            .unwrap();
        let resp_auth = router.dispatch(req_with_auth).await;
        assert_eq!(resp_auth.status(), StatusCode::BAD_REQUEST);

        // 2. Rejects wrong delivery key (401).
        let req_bad_key = http::Request::builder()
            .method("POST")
            .uri("/v1/messages/sealed")
            .header("x-aether-delivery-key", b64::encode_url(b"wrong-delivery-key-0000000000000"))
            .body(full(Bytes::from(env_bytes.clone())))
            .unwrap();
        let resp_bad = router.dispatch(req_bad_key).await;
        assert_eq!(resp_bad.status(), StatusCode::UNAUTHORIZED);

        // 3. Accepts valid delivery key with ZERO Authorization header -> 202 + ServerReceipt + mailbox row with zero sender!
        let req_ok = http::Request::builder()
            .method("POST")
            .uri("/v1/messages/sealed")
            .header("x-aether-delivery-key", &key_b64)
            .body(full(Bytes::from(env_bytes)))
            .unwrap();
        let resp_ok = router.dispatch(req_ok).await;
        assert_eq!(resp_ok.status(), StatusCode::ACCEPTED);
        let receipt_bytes = resp_ok.into_body().collect().await.unwrap().to_bytes();
        let rcpt = wire::ServerReceipt::decode(receipt_bytes).unwrap();
        assert_eq!(rcpt.message_id.as_ref(), &msg_id.0);
        assert_eq!(rcpt.queued_devices, 1);

        let pending = store.pending(recipient, 1, 0, clock.now_ms(), 10).unwrap();
        assert_eq!(pending.len(), 1);
        let sf = wire::ServerFrame::decode(pending[0].payload.clone()).unwrap();
        let Some(wire::server_frame::Body::Deliver(delivered)) = sf.body else {
            panic!("expected Deliver frame");
        };
        assert!(delivered.sender_user.is_empty(), "sender_user must be empty");
        assert_eq!(delivered.sender_device, 0, "sender_device must be 0");
        assert_eq!(delivered.ciphertext.as_ref(), b"sealed-sender-pqxdh-ciphertext");
    }
}
