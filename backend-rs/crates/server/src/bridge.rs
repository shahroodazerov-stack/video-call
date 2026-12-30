//! Stealth edge bridge (`AETHER_ROLE=bridge`) and origin stealth listener (`AETHER_STEALTH_LISTEN`).
//!
//! Responsibilities:
//! * Accepts REALITY-style TLS 1.3 connections on port 443 and transparently splices any
//!   unauthorized connection, active probe, scanner, or replayed ClientHello straight to the
//!   real `cover_origin` website.
//! * Accepts CDN-fronted HTTP/1.1 WebSockets behind Cloudflare/ArvanCloud/Fastly reverse proxies,
//!   serving a generic 404 HTML decoy to probes.
//! * Maintains a blackout-resumable session store (`ResumableStore`, 15 min TTL, 64 KiB buffer)
//!   so clients reconnect after 15 s or 300 s Iran blackouts and resume mid-stream without
//!   losing or duplicating frames.
//! * Supports 2-hop NIN chaining (`Domestic Iran Bridge -> Foreign Bridge -> Hidden Origin`)
//!   as well as direct multiplexed dispatch into the origin gateway `Handler` (relay stream,
//!   unauthenticated sealed sender `POST /v1/messages/sealed`, REST/media HTTP, and TCP TURN).

use crate::call_router::{CallSessionGuard, EphemeralCallRouter};
use crate::net::Handler;
use aether_core::http::{DelayedRelayHandshake, RemoteAddr, boxed};
use aether_stealth::cdn::{CdnServerConfig, cdn_server_accept};
use aether_stealth::mux::{MuxFrame, MuxKind, ResumeBuffer, TunneledHttpRequest, TunneledHttpResponse};
use aether_stealth::reality::{
    AcceptOutcome, IDLE_SCRATCH_CAP, RealityClientConfig, RealityServerConfig, StealthRecordStream, client_handshake,
    now_unix_s, server_accept, splice_to_cover,
};
use aether_stealth::{tune_slow_tcp, tune_socket_buffers};
use bytes::{Bytes, BytesMut};
use http_body::Frame;
use http_body_util::BodyExt;
use std::collections::HashMap;
use std::convert::Infallible;
use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, mpsc, watch};

const MAX_RESUME_AGE: Duration = Duration::from_secs(15 * 60);
const DEFAULT_HOT_TTL: Duration = Duration::from_secs(30);
const DEFAULT_MAX_HOT_SESSIONS: usize = 256;
const DEFAULT_MAX_HIBERNATED_SESSIONS: usize = 16_384;
const DEFAULT_MAX_TOTAL_REPLAY_BYTES: usize = 16 << 20;
const MICRO_HOT_TTL: Duration = Duration::from_secs(15);
const MICRO_MAX_HOT_SESSIONS: usize = 32;
const MICRO_MAX_HIBERNATED_SESSIONS: usize = 8_192;
const COVER_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_TIMEOUT: Duration = Duration::from_secs(30);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(120);

/// Memory and task ceilings for parked blackout-resumable stealth sessions.
///
/// Disconnected sessions start in a small bounded **hot** tier (retaining live relay channels for
/// brief 15 s blackouts so compact `0x20` alias tables survive untouched) and then **hibernate**
/// once `hot_ttl` elapses or `max_hot_sessions` fills: live Tokio tasks and channels are dropped
/// immediately, leaving only compact `< 256 B` metadata plus a globally capped replay pool.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResumableLimits {
    pub max_hot_sessions: usize,
    pub hot_ttl: Duration,
    pub max_hibernated_sessions: usize,
    pub max_age: Duration,
    pub max_total_replay_bytes: usize,
}

impl Default for ResumableLimits {
    fn default() -> Self {
        Self {
            max_hot_sessions: DEFAULT_MAX_HOT_SESSIONS,
            hot_ttl: DEFAULT_HOT_TTL,
            max_hibernated_sessions: DEFAULT_MAX_HIBERNATED_SESSIONS,
            max_age: MAX_RESUME_AGE,
            max_total_replay_bytes: DEFAULT_MAX_TOTAL_REPLAY_BYTES,
        }
    }
}

impl ResumableLimits {
    /// Tight ceilings for 128–512 MiB VPS / micro edge deployments.
    pub fn micro(max_total_replay_bytes: usize) -> Self {
        Self {
            max_hot_sessions: MICRO_MAX_HOT_SESSIONS,
            hot_ttl: MICRO_HOT_TTL,
            max_hibernated_sessions: MICRO_MAX_HIBERNATED_SESSIONS,
            max_age: MAX_RESUME_AGE,
            max_total_replay_bytes: max_total_replay_bytes.max(16 << 10),
        }
    }
}

/// Optional runtime tuning applied to stealth listeners (e.g. `AETHER_PROFILE=micro`).
#[derive(Clone, Default)]
pub struct StealthRuntimeLimits {
    pub socket_buf_bytes: Option<usize>,
    pub resumable: ResumableLimits,
    pub peers: Option<Arc<crate::telemetry::PeerRegistry>>,
    pub calls: Option<Arc<EphemeralCallRouter>>,
}

impl StealthRuntimeLimits {
    pub fn micro(socket_buf_bytes: Option<usize>, replay_pool_bytes: usize) -> Self {
        Self { socket_buf_bytes, resumable: ResumableLimits::micro(replay_pool_bytes), peers: None, calls: None }
    }
}

/// Upstream target for a standalone edge bridge (`AETHER_ROLE=bridge`).
#[derive(Clone)]
pub struct BridgeHopTarget {
    /// Upstream `host:port` (either the next foreign bridge or the hidden origin's stealth port).
    pub addr: String,
    pub client_cfg: RealityClientConfig,
}

/// Configuration for a stealth listener (edge bridge or co-located gateway listener).
#[derive(Clone)]
pub struct StealthListenerConfig {
    pub reality: RealityServerConfig,
    /// Optional CDN WebSocket cover path (e.g. `/api/v2/events`) accepted on plain HTTP behind a CDN.
    pub cdn_path: Option<String>,
    pub max_connections: usize,
    pub per_network: Arc<crate::peers::PeerLimit>,
}

/// Live relay channel parked briefly across an instantaneous blackout drop (hot tier).
struct HotParkedRelay {
    to_gateway: mpsc::Sender<Bytes>,
    from_gateway: mpsc::Receiver<Bytes>,
    bearer: Option<http::HeaderValue>,
    resume: ResumeBuffer,
    parked_at: Instant,
}

/// Hibernated stealth session (zero live Tokio tasks or channels; re-attaches `/v1/relay/stream` on resume).
struct HibernatedRelay {
    bearer: Option<http::HeaderValue>,
    resume: ResumeBuffer,
    parked_at: Instant,
}

enum ResumedSession {
    Hot(HotParkedRelay),
    Hibernated(HibernatedRelay),
}

/// Observable memory/task statistics for [`ResumableStore`].
#[cfg(test)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResumableStats {
    pub hot_count: usize,
    pub hibernated_count: usize,
    pub total_replay_bytes: usize,
}

#[derive(Default)]
struct ResumableInner {
    hot: HashMap<[u8; 16], HotParkedRelay>,
    hibernated: HashMap<[u8; 16], HibernatedRelay>,
    total_replay_bytes: usize,
}

/// Two-tier hot-to-hibernated map of paused stealth sessions awaiting blackout reconnection.
pub struct ResumableStore {
    limits: ResumableLimits,
    inner: Mutex<ResumableInner>,
}

impl Default for ResumableStore {
    fn default() -> Self {
        Self::with_limits_raw(ResumableLimits::default())
    }
}

impl ResumableStore {
    pub fn with_limits(limits: ResumableLimits) -> Arc<Self> {
        Arc::new(Self::with_limits_raw(limits))
    }

    fn with_limits_raw(limits: ResumableLimits) -> Self {
        Self { limits, inner: Mutex::new(ResumableInner::default()) }
    }

    #[cfg(test)]
    pub fn stats(&self) -> ResumableStats {
        let Ok(guard) = self.inner.lock() else {
            return ResumableStats { hot_count: 0, hibernated_count: 0, total_replay_bytes: 0 };
        };
        ResumableStats {
            hot_count: guard.hot.len(),
            hibernated_count: guard.hibernated.len(),
            total_replay_bytes: guard.total_replay_bytes,
        }
    }

    /// Hibernates aged hot entries, expires stale entries, and enforces the global replay byte budget.
    pub fn sweep(&self) {
        let Ok(mut guard) = self.inner.lock() else {
            return;
        };
        self.enforce_limits(&mut guard, Instant::now());
    }

    #[cfg(test)]
    pub(crate) fn park_test_session(
        &self,
        session_id: [u8; 16],
        resume: ResumeBuffer,
        parked_at: Instant,
    ) -> (mpsc::Receiver<Bytes>, mpsc::Sender<Bytes>) {
        let (to_gateway, gw_rx) = mpsc::channel(1);
        let (gw_tx, from_gateway) = mpsc::channel(1);
        self.park(session_id, HotParkedRelay { to_gateway, from_gateway, bearer: None, resume, parked_at });
        (gw_rx, gw_tx)
    }

    fn park(&self, session_id: [u8; 16], mut state: HotParkedRelay) {
        state.resume.shrink_idle();
        let Ok(mut guard) = self.inner.lock() else {
            return;
        };
        let now = state.parked_at;
        if let Some(old) = guard.hot.remove(&session_id) {
            guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(old.resume.queued_bytes());
        }
        if let Some(old) = guard.hibernated.remove(&session_id) {
            guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(old.resume.queued_bytes());
        }
        guard.total_replay_bytes = guard.total_replay_bytes.saturating_add(state.resume.queued_bytes());
        if self.limits.max_hot_sessions == 0 {
            guard.hibernated.insert(
                session_id,
                HibernatedRelay { bearer: state.bearer, resume: state.resume, parked_at: state.parked_at },
            );
        } else {
            guard.hot.insert(session_id, state);
        }
        self.enforce_limits(&mut guard, now);
    }

    fn take(&self, session_id: &[u8; 16]) -> Option<ResumedSession> {
        let Ok(mut guard) = self.inner.lock() else {
            return None;
        };
        let now = Instant::now();
        if let Some(entry) = guard.hot.remove(session_id) {
            guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(entry.resume.queued_bytes());
            return (now.duration_since(entry.parked_at) < self.limits.max_age).then_some(ResumedSession::Hot(entry));
        }
        if let Some(entry) = guard.hibernated.remove(session_id) {
            guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(entry.resume.queued_bytes());
            return (now.duration_since(entry.parked_at) < self.limits.max_age)
                .then_some(ResumedSession::Hibernated(entry));
        }
        None
    }

    fn enforce_limits(&self, guard: &mut ResumableInner, now: Instant) {
        // 1. Demote expired hot sessions into the task-free hibernated tier.
        let to_hibernate: Vec<[u8; 16]> = guard
            .hot
            .iter()
            .filter(|(_, v)| now.duration_since(v.parked_at) >= self.limits.hot_ttl)
            .map(|(k, _)| *k)
            .collect();
        for sid in to_hibernate {
            if let Some(hot) = guard.hot.remove(&sid) {
                guard
                    .hibernated
                    .insert(sid, HibernatedRelay { bearer: hot.bearer, resume: hot.resume, parked_at: hot.parked_at });
            }
        }
        while guard.hot.len() > self.limits.max_hot_sessions {
            let Some(oldest) = guard.hot.iter().min_by_key(|(_, v)| v.parked_at).map(|(k, _)| *k) else {
                break;
            };
            if let Some(hot) = guard.hot.remove(&oldest) {
                guard.hibernated.insert(
                    oldest,
                    HibernatedRelay { bearer: hot.bearer, resume: hot.resume, parked_at: hot.parked_at },
                );
            }
        }

        // 2. Evict sessions past max_age or beyond max_hibernated_sessions.
        let mut freed = 0usize;
        guard.hibernated.retain(|_, v| {
            let keep = now.duration_since(v.parked_at) < self.limits.max_age;
            if !keep {
                freed = freed.saturating_add(v.resume.queued_bytes());
            }
            keep
        });
        guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(freed);
        while guard.hibernated.len() > self.limits.max_hibernated_sessions {
            let Some(oldest) = guard.hibernated.iter().min_by_key(|(_, v)| v.parked_at).map(|(k, _)| *k) else {
                break;
            };
            if let Some(old) = guard.hibernated.remove(&oldest) {
                guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(old.resume.queued_bytes());
            }
        }

        // 3. Enforce strict global replay byte ceiling by trimming oldest hibernated (then hot) buffers.
        if guard.total_replay_bytes > self.limits.max_total_replay_bytes {
            let mut order: Vec<([u8; 16], Instant)> = guard
                .hibernated
                .iter()
                .filter(|(_, v)| v.resume.queued_bytes() > 0)
                .map(|(k, v)| (*k, v.parked_at))
                .collect();
            order.sort_by_key(|(_, ts)| *ts);
            for (sid, _) in order {
                if guard.total_replay_bytes <= self.limits.max_total_replay_bytes {
                    break;
                }
                if let Some(entry) = guard.hibernated.get_mut(&sid) {
                    let excess = guard.total_replay_bytes - self.limits.max_total_replay_bytes;
                    let target = entry.resume.queued_bytes().saturating_sub(excess);
                    let trimmed = entry.resume.trim_to_budget(target);
                    guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(trimmed);
                }
            }
        }
        if guard.total_replay_bytes > self.limits.max_total_replay_bytes {
            let mut order: Vec<([u8; 16], Instant)> =
                guard.hot.iter().filter(|(_, v)| v.resume.queued_bytes() > 0).map(|(k, v)| (*k, v.parked_at)).collect();
            order.sort_by_key(|(_, ts)| *ts);
            for (sid, _) in order {
                if guard.total_replay_bytes <= self.limits.max_total_replay_bytes {
                    break;
                }
                if let Some(entry) = guard.hot.get_mut(&sid) {
                    let excess = guard.total_replay_bytes - self.limits.max_total_replay_bytes;
                    let target = entry.resume.queued_bytes().saturating_sub(excess);
                    let trimmed = entry.resume.trim_to_budget(target);
                    guard.total_replay_bytes = guard.total_replay_bytes.saturating_sub(trimmed);
                }
            }
        }
    }
}

struct StreamBody(mpsc::Receiver<Bytes>);

impl http_body::Body for StreamBody {
    type Data = Bytes;
    type Error = Infallible;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, Infallible>>> {
        self.0.poll_recv(cx).map(|b| b.map(|bytes| Ok(Frame::data(bytes))))
    }
}

/// Serves stealth REALITY + CDN connections directly into an origin gateway `Handler`.
#[cfg(test)]
pub async fn serve_gateway_stealth<H: Handler>(
    listener: TcpListener,
    cfg: StealthListenerConfig,
    handler: Arc<H>,
    shutdown: watch::Receiver<bool>,
) {
    serve_gateway_stealth_with_limits(listener, cfg, handler, StealthRuntimeLimits::default(), shutdown).await;
}

/// Serves stealth REALITY + CDN connections with explicit memory and socket buffer ceilings.
pub async fn serve_gateway_stealth_with_limits<H: Handler>(
    listener: TcpListener,
    cfg: StealthListenerConfig,
    handler: Arc<H>,
    runtime_limits: StealthRuntimeLimits,
    mut shutdown: watch::Receiver<bool>,
) {
    let permits = Arc::new(Semaphore::new(cfg.max_connections));
    let resumable = ResumableStore::with_limits(runtime_limits.resumable);
    let calls = runtime_limits.calls.clone().unwrap_or_else(EphemeralCallRouter::new);
    let peers = runtime_limits.peers.clone();
    let cfg = Arc::new(cfg);

    let sweep_store = resumable.clone();
    let mut sweep_stop = shutdown.clone();
    let sweep_every = runtime_limits.resumable.hot_ttl.max(Duration::from_secs(5));
    tokio::spawn(async move {
        let mut tick = tokio::time::interval(sweep_every);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        tick.tick().await;
        loop {
            tokio::select! {
                _ = tick.tick() => sweep_store.sweep(),
                _ = sweep_stop.changed() => break,
            }
        }
    });

    loop {
        let permit = tokio::select! {
            p = permits.clone().acquire_owned() => match p { Ok(p) => p, Err(_) => break },
            _ = shutdown.changed() => break,
        };
        let (tcp, peer) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(20)).await;
                    continue;
                }
            },
            _ = shutdown.changed() => break,
        };
        let Some(slot) = cfg.per_network.admit(peer.ip()) else {
            continue;
        };
        tune_slow_tcp(&tcp, false);
        tune_socket_buffers(&tcp, runtime_limits.socket_buf_bytes);
        let peer_handle = peers.as_ref().map(|reg| reg.register(peer, "stealth"));
        let cfg = cfg.clone();
        let handler = handler.clone();
        let resumable = resumable.clone();
        let calls = calls.clone();
        let mut stop = shutdown.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _slot = slot;
            tokio::select! {
                _ = handle_gateway_conn(tcp, peer, &cfg, &*handler, &resumable, &calls) => {},
                _ = stop.changed() => {},
                () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {},
            }
        });
    }
}

/// Serves a standalone replaceable edge bridge (`AETHER_ROLE=bridge`) forwarding authenticated
/// stealth tunnels to an upstream hidden origin stealth port or a second foreign bridge hop.
#[cfg(test)]
pub async fn serve_edge_bridge(
    listener: TcpListener,
    cfg: StealthListenerConfig,
    upstream: BridgeHopTarget,
    shutdown: watch::Receiver<bool>,
) {
    serve_edge_bridge_with_limits(listener, cfg, upstream, StealthRuntimeLimits::default(), shutdown).await;
}

/// Serves a standalone edge bridge with explicit kernel socket buffer limits.
pub async fn serve_edge_bridge_with_limits(
    listener: TcpListener,
    cfg: StealthListenerConfig,
    upstream: BridgeHopTarget,
    runtime_limits: StealthRuntimeLimits,
    mut shutdown: watch::Receiver<bool>,
) {
    let permits = Arc::new(Semaphore::new(cfg.max_connections));
    let cfg = Arc::new(cfg);
    let upstream = Arc::new(upstream);
    let socket_buf_bytes = runtime_limits.socket_buf_bytes;
    let peers = runtime_limits.peers.clone();

    loop {
        let permit = tokio::select! {
            p = permits.clone().acquire_owned() => match p { Ok(p) => p, Err(_) => break },
            _ = shutdown.changed() => break,
        };
        let (tcp, peer) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(20)).await;
                    continue;
                }
            },
            _ = shutdown.changed() => break,
        };
        let Some(slot) = cfg.per_network.admit(peer.ip()) else {
            continue;
        };
        tune_slow_tcp(&tcp, false);
        tune_socket_buffers(&tcp, socket_buf_bytes);
        let peer_handle = peers.as_ref().map(|reg| reg.register(peer, "stealth"));
        let cfg = cfg.clone();
        let upstream = upstream.clone();
        let mut stop = shutdown.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _slot = slot;
            tokio::select! {
                _ = handle_bridge_hop_conn(tcp, &cfg, &upstream, socket_buf_bytes, peer_handle.as_ref()) => {},
                _ = stop.changed() => {},
                () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {},
            }
        });
    }
}

/// Detects TLS ClientHello vs CDN-fronted HTTP WebSocket on a single port, authenticates
/// the client or transparently splices probes, and forwards frames to the next stealth hop.
async fn handle_bridge_hop_conn(
    tcp: TcpStream,
    cfg: &StealthListenerConfig,
    upstream: &BridgeHopTarget,
    socket_buf_bytes: Option<usize>,
    peer_handle: Option<&crate::telemetry::PeerHandle>,
) {
    let mut peek = [0u8; 4];
    let n = match tokio::time::timeout(HANDSHAKE_TIMEOUT, tcp.peek(&mut peek)).await {
        Ok(Ok(n)) if n > 0 => n,
        _ => return,
    };
    let now = now_unix_s();
    if peek[0] != 0x16 && n >= 4 && &peek == b"GET " && cfg.cdn_path.is_some() {
        let cdn_cfg =
            CdnServerConfig { expected_path: cfg.cdn_path.clone().unwrap_or_default(), inner: cfg.reality.clone() };
        if let Ok(Ok(Some(client_stream))) =
            tokio::time::timeout(HANDSHAKE_TIMEOUT, cdn_server_accept(tcp, &cdn_cfg, now)).await
        {
            let _ = forward_stream_to_hop(client_stream, upstream, socket_buf_bytes, peer_handle).await;
        }
        return;
    }

    match tokio::time::timeout(HANDSHAKE_TIMEOUT, server_accept(tcp, &cfg.reality, now, None)).await {
        Ok(Ok(AcceptOutcome::Authenticated { stream, .. })) => {
            let _ = forward_stream_to_hop(*stream, upstream, socket_buf_bytes, peer_handle).await;
        }
        Ok(Ok(AcceptOutcome::Probe { stream, initial_bytes })) => {
            let _ = splice_to_cover(stream, &initial_bytes, &cfg.reality.cover_origin, COVER_CONNECT_TIMEOUT).await;
        }
        _ => {}
    }
}

/// Opens a fresh encrypted REALITY TLS 1.3 connection to the next hop (foreign bridge or
/// hidden origin stealth listener) and pumps authenticated frames bidirectionally with zero
/// steady-state per-frame heap allocations.
async fn forward_stream_to_hop<S: AsyncRead + AsyncWrite + Unpin>(
    mut downstream: StealthRecordStream<S>,
    upstream: &BridgeHopTarget,
    socket_buf_bytes: Option<usize>,
    peer_handle: Option<&crate::telemetry::PeerHandle>,
) -> io::Result<()> {
    let up_tcp = tokio::time::timeout(UPSTREAM_TIMEOUT, TcpStream::connect(&upstream.addr))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "upstream bridge timeout"))??;
    let _ = up_tcp.set_nodelay(true);
    tune_socket_buffers(&up_tcp, socket_buf_bytes);
    let mut up_stream =
        tokio::time::timeout(UPSTREAM_TIMEOUT, client_handshake(up_tcp, &upstream.client_cfg, now_unix_s()))
            .await
            .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "upstream handshake timeout"))?
            .map_err(|e| io::Error::other(e.to_string()))?;

    let mut down_buf = Vec::new();
    let mut up_buf = Vec::new();
    let idle_shrink = Duration::from_secs(30);
    loop {
        tokio::select! {
            r = downstream.recv_frame_into(&mut down_buf) => match r {
                Ok(true) => {
                    if let Some(h) = peer_handle {
                        h.add_rx(down_buf.len() as u64);
                    }
                    up_stream.send_frame(&down_buf).await.map_err(|e| io::Error::other(e.to_string()))?;
                    if down_buf.capacity() > IDLE_SCRATCH_CAP {
                        down_buf = Vec::new();
                    }
                }
                Ok(false) => return Ok(()),
                Err(e) => return Err(io::Error::other(e.to_string())),
            },
            r = up_stream.recv_frame_into(&mut up_buf) => match r {
                Ok(true) => {
                    if let Some(h) = peer_handle {
                        h.add_tx(up_buf.len() as u64);
                    }
                    downstream.send_frame(&up_buf).await.map_err(|e| io::Error::other(e.to_string()))?;
                    if up_buf.capacity() > IDLE_SCRATCH_CAP {
                        up_buf = Vec::new();
                    }
                }
                Ok(false) => return Ok(()),
                Err(e) => return Err(io::Error::other(e.to_string())),
            },
            () = tokio::time::sleep(idle_shrink),
                if downstream.scratch_capacity_bytes() > 0
                    || up_stream.scratch_capacity_bytes() > 0
                    || down_buf.capacity() > 0
                    || up_buf.capacity() > 0 =>
            {
                downstream.shrink_idle();
                up_stream.shrink_idle();
                down_buf = Vec::new();
                up_buf = Vec::new();
            }
        }
    }
}

async fn handle_gateway_conn<H: Handler>(
    tcp: TcpStream,
    peer: SocketAddr,
    cfg: &StealthListenerConfig,
    handler: &H,
    resumable: &ResumableStore,
    calls: &Arc<EphemeralCallRouter>,
) {
    let mut peek = [0u8; 4];
    let n = match tokio::time::timeout(HANDSHAKE_TIMEOUT, tcp.peek(&mut peek)).await {
        Ok(Ok(n)) if n > 0 => n,
        _ => return,
    };
    let now = now_unix_s();
    if peek[0] != 0x16 && n >= 4 && &peek == b"GET " && cfg.cdn_path.is_some() {
        let cdn_cfg =
            CdnServerConfig { expected_path: cfg.cdn_path.clone().unwrap_or_default(), inner: cfg.reality.clone() };
        if let Ok(Ok(Some(stream))) =
            tokio::time::timeout(HANDSHAKE_TIMEOUT, cdn_server_accept(tcp, &cdn_cfg, now)).await
        {
            let _ = serve_mux_session_with_calls(stream, peer, handler, resumable, calls).await;
        }
        return;
    }

    match tokio::time::timeout(HANDSHAKE_TIMEOUT, server_accept(tcp, &cfg.reality, now, None)).await {
        Ok(Ok(AcceptOutcome::Authenticated { stream, .. })) => {
            let _ = serve_mux_session_with_calls(*stream, peer, handler, resumable, calls).await;
        }
        Ok(Ok(AcceptOutcome::Probe { stream, initial_bytes })) => {
            let _ = splice_to_cover(stream, &initial_bytes, &cfg.reality.cover_origin, COVER_CONNECT_TIMEOUT).await;
        }
        _ => {}
    }
}

/// Runs the multiplexed, blackout-resumable gateway session over an authenticated stealth stream.
#[allow(dead_code)]
pub async fn serve_mux_session<S: AsyncRead + AsyncWrite + Unpin, H: Handler>(
    stream: StealthRecordStream<S>,
    peer: SocketAddr,
    handler: &H,
    resumable: &ResumableStore,
) -> io::Result<()> {
    let calls = EphemeralCallRouter::new();
    serve_mux_session_with_calls(stream, peer, handler, resumable, &calls).await
}

/// Runs the multiplexed stealth session with shared ephemeral `MuxKind::CallMedia` routing.
pub async fn serve_mux_session_with_calls<S: AsyncRead + AsyncWrite + Unpin, H: Handler>(
    mut stream: StealthRecordStream<S>,
    peer: SocketAddr,
    handler: &H,
    resumable: &ResumableStore,
    calls: &Arc<EphemeralCallRouter>,
) -> io::Result<()> {
    let mut session_id = stream.session_id;
    let mut relay_tx: Option<mpsc::Sender<Bytes>> = None;
    let mut relay_rx: Option<mpsc::Receiver<Bytes>> = None;
    let mut relay_bearer: Option<http::HeaderValue> = None;
    let mut resume = ResumeBuffer::new();
    let call_guard = calls.register_connection();
    let idle_shrink = Duration::from_secs(30);

    let result = loop {
        if let Some(rx) = relay_rx.as_mut() {
            tokio::select! {
                inbound = stream.recv_frame() => {
                    let Some(raw) = (match inbound {
                        Ok(v) => v,
                        Err(e) => break Err(io::Error::other(e.to_string())),
                    }) else {
                        break Ok(());
                    };
                    if let Err(e) = dispatch_mux_frame(
                        raw,
                        &mut stream,
                        peer,
                        handler,
                        resumable,
                        calls,
                        &call_guard,
                        &mut session_id,
                        &mut relay_tx,
                        &mut relay_rx,
                        &mut relay_bearer,
                        &mut resume,
                    ).await {
                        break Err(e);
                    }
                }
                outbound_call = call_guard.recv() => {
                    let Some(call_payload) = outbound_call else {
                        continue;
                    };
                    // Ephemeral real-time call frames NEVER enter the reliable 64 KiB replay ring.
                    let mux = MuxFrame {
                        kind: MuxKind::CallMedia,
                        seq: 0,
                        ack: resume.last_rx_seq(),
                        payload: call_payload,
                    };
                    if let Err(e) = send_mux(&mut stream, &mux).await {
                        break Err(e);
                    }
                }
                outbound = rx.recv() => {
                    let Some(frame_bytes) = outbound else {
                        relay_rx = None;
                        relay_tx = None;
                        continue;
                    };
                    let (seq, ack) = resume.record_outbound(frame_bytes.clone());
                    let mux = MuxFrame {
                        kind: MuxKind::RelayData,
                        seq,
                        ack,
                        payload: frame_bytes,
                    };
                    if let Err(e) = send_mux(&mut stream, &mux).await {
                        break Err(e);
                    }
                }
                () = tokio::time::sleep(idle_shrink), if stream.scratch_capacity_bytes() > 0 => {
                    stream.shrink_idle();
                    resume.shrink_idle();
                }
            }
        } else {
            tokio::select! {
                inbound = stream.recv_frame() => {
                    let raw = match inbound {
                        Ok(Some(v)) => v,
                        Ok(None) => break Ok(()),
                        Err(e) => break Err(io::Error::other(e.to_string())),
                    };
                    if let Err(e) = dispatch_mux_frame(
                        raw,
                        &mut stream,
                        peer,
                        handler,
                        resumable,
                        calls,
                        &call_guard,
                        &mut session_id,
                        &mut relay_tx,
                        &mut relay_rx,
                        &mut relay_bearer,
                        &mut resume,
                    )
                    .await
                    {
                        break Err(e);
                    }
                }
                outbound_call = call_guard.recv() => {
                    let Some(call_payload) = outbound_call else {
                        continue;
                    };
                    let mux = MuxFrame {
                        kind: MuxKind::CallMedia,
                        seq: 0,
                        ack: resume.last_rx_seq(),
                        payload: call_payload,
                    };
                    if let Err(e) = send_mux(&mut stream, &mux).await {
                        break Err(e);
                    }
                }
                () = tokio::time::sleep(idle_shrink), if stream.scratch_capacity_bytes() > 0 => {
                    stream.shrink_idle();
                    resume.shrink_idle();
                }
            }
        }
    };

    drop(call_guard);
    // Park live relay channels briefly (hot tier); ResumableStore automatically hibernates them
    // into compact task-free metadata once hot_ttl expires or hot capacity fills.
    if let (Some(to_gateway), Some(from_gateway)) = (relay_tx, relay_rx) {
        resumable.park(
            session_id,
            HotParkedRelay { to_gateway, from_gateway, bearer: relay_bearer, resume, parked_at: Instant::now() },
        );
    }
    result
}

/// Opens a live `/v1/relay/stream` session against `handler` and returns `(status, Option<(tx, rx)>)`.
async fn open_relay_stream<H: Handler>(
    handler: &H,
    peer: SocketAddr,
    bearer: http::HeaderValue,
) -> io::Result<(u16, Option<(mpsc::Sender<Bytes>, mpsc::Receiver<Bytes>)>)> {
    let (in_tx, in_rx) = mpsc::channel::<Bytes>(16);
    let mut req = http::Request::post("/v1/relay/stream")
        .header(http::header::CONTENT_TYPE, "application/vnd.aether.frames")
        .header(http::header::AUTHORIZATION, bearer)
        .body(boxed(StreamBody(in_rx)))
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "relay req"))?;
    req.extensions_mut().insert(RemoteAddr(peer));
    req.extensions_mut().insert(DelayedRelayHandshake);
    let resp = handler.handle(req).await;
    let status = resp.status().as_u16();
    if status != 200 {
        return Ok((status, None));
    }
    let (out_tx, out_rx) = mpsc::channel::<Bytes>(32);
    let mut body = resp.into_body();
    tokio::spawn(async move {
        while let Some(Ok(frame)) = body.frame().await {
            if let Ok(data) = frame.into_data()
                && !data.is_empty()
                && out_tx.send(data).await.is_err()
            {
                break;
            }
        }
    });
    Ok((status, Some((in_tx, out_rx))))
}

#[allow(clippy::too_many_arguments)]
async fn dispatch_mux_frame<S: AsyncRead + AsyncWrite + Unpin, H: Handler>(
    raw: Bytes,
    stream: &mut StealthRecordStream<S>,
    peer: SocketAddr,
    handler: &H,
    resumable: &ResumableStore,
    calls: &EphemeralCallRouter,
    call_guard: &CallSessionGuard,
    session_id: &mut [u8; 16],
    relay_tx: &mut Option<mpsc::Sender<Bytes>>,
    relay_rx: &mut Option<mpsc::Receiver<Bytes>>,
    relay_bearer: &mut Option<http::HeaderValue>,
    resume: &mut ResumeBuffer,
) -> io::Result<()> {
    let mux = MuxFrame::decode(raw)?;
    if mux.ack > 0 {
        resume.acknowledge(mux.ack);
    }
    match mux.kind {
        MuxKind::ResumeReq => {
            let (old_id, client_last_rx) = mux.parse_resume_req()?;
            match resumable.take(&old_id) {
                Some(ResumedSession::Hot(mut parked)) if parked.resume.can_resume_from(client_last_rx) => {
                    parked.resume.acknowledge(client_last_rx);
                    let replay = parked.resume.replay_after(client_last_rx);
                    let server_last_rx = parked.resume.last_rx_seq();
                    *session_id = old_id;
                    *relay_tx = Some(parked.to_gateway);
                    *relay_rx = Some(parked.from_gateway);
                    *relay_bearer = parked.bearer;
                    *resume = parked.resume;
                    send_mux(stream, &MuxFrame::resume_resp(true, server_last_rx)).await?;
                    for (seq, payload) in replay {
                        let f = MuxFrame { kind: MuxKind::RelayData, seq, ack: server_last_rx, payload };
                        send_mux(stream, &f).await?;
                    }
                }
                Some(ResumedSession::Hibernated(mut hib)) if hib.resume.can_resume_from(client_last_rx) => {
                    // Re-attach a fresh relay stream so messages stored in the mailbox during hibernation drain.
                    let reattached = if let Some(bearer) = hib.bearer.clone() {
                        open_relay_stream(handler, peer, bearer).await?.1
                    } else {
                        None
                    };
                    if let Some((tx, rx)) = reattached {
                        hib.resume.acknowledge(client_last_rx);
                        let replay = hib.resume.replay_after(client_last_rx);
                        let server_last_rx = hib.resume.last_rx_seq();
                        *session_id = old_id;
                        *relay_tx = Some(tx);
                        *relay_rx = Some(rx);
                        *relay_bearer = hib.bearer;
                        *resume = hib.resume;
                        send_mux(stream, &MuxFrame::resume_resp(true, server_last_rx)).await?;
                        for (seq, payload) in replay {
                            let f = MuxFrame { kind: MuxKind::RelayData, seq, ack: server_last_rx, payload };
                            send_mux(stream, &f).await?;
                        }
                    } else {
                        send_mux(stream, &MuxFrame::resume_resp(false, 0)).await?;
                    }
                }
                _ => {
                    send_mux(stream, &MuxFrame::resume_resp(false, 0)).await?;
                }
            }
        }
        MuxKind::RelayOpen => {
            let bearer = http::HeaderValue::from_bytes(&mux.payload)
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "bad bearer header"))?;
            if !bearer.as_bytes().starts_with(b"Bearer ") {
                send_status_resp(stream, MuxKind::RelayOpenResp, 401).await?;
                return Ok(());
            }
            let (status, channels) = open_relay_stream(handler, peer, bearer.clone()).await?;
            if status == 200 {
                let mut open_payload = BytesMut::with_capacity(18);
                open_payload.extend_from_slice(&status.to_be_bytes());
                open_payload.extend_from_slice(session_id);
                send_mux(
                    stream,
                    &MuxFrame {
                        kind: MuxKind::RelayOpenResp,
                        seq: 0,
                        ack: resume.last_rx_seq(),
                        payload: open_payload.freeze(),
                    },
                )
                .await?;
            } else {
                send_status_resp(stream, MuxKind::RelayOpenResp, status).await?;
            }
            if let Some((in_tx, out_rx)) = channels {
                *relay_tx = Some(in_tx);
                *relay_rx = Some(out_rx);
                *relay_bearer = Some(bearer);
            }
        }
        MuxKind::RelayData => {
            if !resume.accept_inbound(mux.seq) {
                // Duplicate frame from blackout replay: acknowledge silently, never re-deliver!
                let ack_frame =
                    MuxFrame { kind: MuxKind::Ack, seq: 0, ack: resume.last_rx_seq(), payload: Bytes::new() };
                send_mux(stream, &ack_frame).await?;
                return Ok(());
            }
            if let Some(tx) = relay_tx.as_ref()
                && tx.send(mux.payload).await.is_err()
            {
                *relay_tx = None;
                *relay_rx = None;
            }
        }
        MuxKind::CallMedia => {
            // Ephemeral drop-oldest routing by random call_id; malformed packets are dropped cleanly.
            let _ = calls.route(call_guard, mux.payload);
        }
        MuxKind::UnauthSealedReq => {
            // Unauthenticated sealed-sender channel: ZERO Authorization header!
            // Wire layout: [req_id: u16_be][access_key_len: u8][access_key][protobuf EncryptedMessage]
            if mux.payload.len() < 4 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "short sealed req"));
            }
            let req_id = u16::from_be_bytes([mux.payload[0], mux.payload[1]]);
            let key_len = usize::from(mux.payload[2]);
            if mux.payload.len() < 3 + key_len {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "short sealed key"));
            }
            let access_key_b64 =
                base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, &mux.payload[3..3 + key_len]);
            let body = mux.payload.slice(3 + key_len..);
            let mut req = http::Request::post("/v1/messages/sealed")
                .header(http::header::CONTENT_TYPE, aether_core::http::PROTOBUF_CONTENT_TYPE)
                .header("x-aether-delivery-key", access_key_b64)
                .body(aether_core::http::full(body))
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "sealed http req"))?;
            req.extensions_mut().insert(RemoteAddr(peer));
            let resp = handler.handle(req).await;
            let status = resp.status().as_u16();
            let mut payload = BytesMut::with_capacity(4);
            payload.extend_from_slice(&req_id.to_be_bytes());
            payload.extend_from_slice(&status.to_be_bytes());
            let reply = MuxFrame {
                kind: MuxKind::UnauthSealedResp,
                seq: 0,
                ack: resume.last_rx_seq(),
                payload: payload.freeze(),
            };
            send_mux(stream, &reply).await?;
        }
        MuxKind::HttpReq => {
            let treq = TunneledHttpRequest::decode(mux.payload)?;
            let method = http::Method::from_bytes(treq.method.as_bytes())
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "http method"))?;
            let mut builder = http::Request::builder().method(method).uri(&treq.path);
            for (k, v) in &treq.headers {
                builder = builder.header(k.as_str(), v.as_str());
            }
            let mut req = builder
                .body(aether_core::http::full(treq.body))
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "http build"))?;
            req.extensions_mut().insert(RemoteAddr(peer));
            let resp = handler.handle(req).await;
            let status = resp.status().as_u16();
            let headers = resp
                .headers()
                .iter()
                .filter_map(|(k, v)| v.to_str().ok().map(|s| (k.as_str().to_owned(), s.to_owned())))
                .take(32)
                .collect();
            let body_bytes = resp.into_body().collect().await.map(|c| c.to_bytes()).unwrap_or_default();
            let tresp = TunneledHttpResponse { req_id: treq.req_id, status, headers, body: body_bytes };
            let encoded = tresp.encode()?;
            let reply = MuxFrame { kind: MuxKind::HttpResp, seq: 0, ack: resume.last_rx_seq(), payload: encoded };
            send_mux(stream, &reply).await?;
        }
        MuxKind::Ping => {
            let pong = MuxFrame { kind: MuxKind::Pong, seq: 0, ack: resume.last_rx_seq(), payload: mux.payload };
            send_mux(stream, &pong).await?;
        }
        MuxKind::Ack | MuxKind::Pong | MuxKind::TurnData => {}
        MuxKind::RelayOpenResp | MuxKind::UnauthSealedResp | MuxKind::HttpResp | MuxKind::ResumeResp => {}
    }
    Ok(())
}

async fn send_mux<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut StealthRecordStream<S>,
    frame: &MuxFrame,
) -> io::Result<()> {
    if frame.payload.len() > aether_stealth::mux::MAX_MUX_PAYLOAD {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "mux payload too large"));
    }
    let header = frame.header_bytes();
    stream.send_frame_with_header(&header, &frame.payload).await.map_err(|e| io::Error::other(e.to_string()))
}

async fn send_status_resp<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut StealthRecordStream<S>,
    kind: MuxKind,
    status: u16,
) -> io::Result<()> {
    let frame = MuxFrame { kind, seq: 0, ack: 0, payload: Bytes::copy_from_slice(&status.to_be_bytes()) };
    send_mux(stream, &frame).await
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use aether_stealth::reality::{FLAG_BUCKET_PADDING, ReplayCache};
    use aether_stealth::x25519::SecretKey;

    struct TestGateway;

    impl Handler for TestGateway {
        async fn handle(&self, req: aether_core::http::Request) -> aether_core::http::Response {
            match req.uri().path() {
                "/v1/relay/stream" => {
                    if req.headers().get(http::header::AUTHORIZATION).and_then(|v| v.to_str().ok())
                        != Some("Bearer valid-token")
                    {
                        return aether_core::http::status(http::StatusCode::UNAUTHORIZED);
                    }
                    http::Response::new(req.into_body())
                }
                "/v1/messages/sealed" => {
                    // Must NEVER carry Authorization!
                    assert!(req.headers().get(http::header::AUTHORIZATION).is_none());
                    assert!(req.headers().get("x-aether-delivery-key").is_some());
                    aether_core::http::status(http::StatusCode::ACCEPTED)
                }
                "/healthz" => aether_core::http::text(http::StatusCode::OK, "ok"),
                _ => aether_core::http::status(http::StatusCode::NOT_FOUND),
            }
        }
    }

    #[tokio::test]
    async fn two_hop_nin_bridge_chain_relays_and_resumes_across_blackout() {
        // Topology: Client -> Domestic Iran Bridge -> Foreign Origin Stealth Gateway
        // Origin IP is completely hidden from client AND active probes splice to cover site.
        let origin_sk = SecretKey::generate().unwrap();
        let origin_pk = origin_sk.public_key();
        let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin_addr = origin_listener.local_addr().unwrap();

        let (stop_tx, stop_rx) = watch::channel(false);
        let origin_cfg = StealthListenerConfig {
            reality: RealityServerConfig {
                static_secret: origin_sk,
                allowed_short_ids: vec![[0xaa, 0xbb, 0xcc, 0xdd]],
                allowed_snis: vec!["origin-cover.example".into()],
                cover_origin: "127.0.0.1:1".into(),
                bucket_padding: true,
                replay_cache: ReplayCache::new(),
            },
            cdn_path: None,
            max_connections: 100,
            per_network: crate::peers::PeerLimit::new(0),
        };
        let origin_task =
            tokio::spawn(serve_gateway_stealth(origin_listener, origin_cfg, Arc::new(TestGateway), stop_rx.clone()));

        // Domestic Iran NIN bridge forwarding to origin_addr over REALITY.
        let bridge_sk = SecretKey::generate().unwrap();
        let bridge_pk = bridge_sk.public_key();
        let bridge_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let bridge_addr = bridge_listener.local_addr().unwrap();
        let bridge_cfg = StealthListenerConfig {
            reality: RealityServerConfig {
                static_secret: bridge_sk,
                allowed_short_ids: vec![[0x11, 0x22, 0x33, 0x44]],
                allowed_snis: vec!["iran-cover.example".into()],
                cover_origin: "127.0.0.1:1".into(),
                bucket_padding: true,
                replay_cache: ReplayCache::new(),
            },
            cdn_path: Some("/api/v2/events".into()),
            max_connections: 100,
            per_network: crate::peers::PeerLimit::new(0),
        };
        let hop_target = BridgeHopTarget {
            addr: origin_addr.to_string(),
            client_cfg: RealityClientConfig {
                cover_sni: "origin-cover.example".into(),
                bridge_public_key: origin_pk,
                short_id: [0xaa, 0xbb, 0xcc, 0xdd],
                flags: FLAG_BUCKET_PADDING,
                resume_hint: [0; 6],
                bucket_padding: true,
            },
        };
        let bridge_task = tokio::spawn(serve_edge_bridge(bridge_listener, bridge_cfg, hop_target, stop_rx));

        // Client connects ONLY to the domestic bridge using cover SNI "iran-cover.example".
        let client_cfg = RealityClientConfig {
            cover_sni: "iran-cover.example".into(),
            bridge_public_key: bridge_pk,
            short_id: [0x11, 0x22, 0x33, 0x44],
            flags: FLAG_BUCKET_PADDING,
            resume_hint: [0; 6],
            bucket_padding: true,
        };
        let tcp1 = TcpStream::connect(bridge_addr).await.unwrap();
        let mut s1 = client_handshake(tcp1, &client_cfg, now_unix_s()).await.unwrap();

        // 1. Open authenticated relay stream and exchange a message.
        let open =
            MuxFrame { kind: MuxKind::RelayOpen, seq: 0, ack: 0, payload: Bytes::from_static(b"Bearer valid-token") };
        s1.send_frame(&open.encode().unwrap()).await.unwrap();
        let open_resp = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
        assert_eq!(open_resp.kind, MuxKind::RelayOpenResp);
        assert_eq!(&open_resp.payload[..2], &200u16.to_be_bytes());
        let origin_session_id: [u8; 16] = open_resp.payload[2..18].try_into().unwrap();

        let msg1 = MuxFrame {
            kind: MuxKind::RelayData,
            seq: 1,
            ack: 0,
            payload: Bytes::from_static(b"\x00\x00\x00\x05hello"),
        };
        s1.send_frame(&msg1.encode().unwrap()).await.unwrap();
        let echo1 = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
        assert_eq!(echo1.kind, MuxKind::RelayData);
        assert_eq!(echo1.payload.as_ref(), b"\x00\x00\x00\x05hello");

        // 2. Send unauthenticated sealed-sender message over same tunnel (no Bearer!).
        let mut sealed_payload = BytesMut::new();
        sealed_payload.extend_from_slice(&9u16.to_be_bytes());
        sealed_payload.extend_from_slice(&[16u8]);
        sealed_payload.extend_from_slice(&[0x55u8; 16]);
        sealed_payload.extend_from_slice(b"sealed-ciphertext");
        let sealed_req =
            MuxFrame { kind: MuxKind::UnauthSealedReq, seq: 0, ack: echo1.seq, payload: sealed_payload.freeze() };
        s1.send_frame(&sealed_req.encode().unwrap()).await.unwrap();
        let sealed_resp = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
        assert_eq!(sealed_resp.kind, MuxKind::UnauthSealedResp);
        assert_eq!(&sealed_resp.payload[..2], &9u16.to_be_bytes());
        assert_eq!(&sealed_resp.payload[2..4], &202u16.to_be_bytes());

        // 3. Tunneled HTTP GET /healthz through the 2-hop bridge.
        let hreq = TunneledHttpRequest {
            req_id: 3,
            method: "GET".into(),
            path: "/healthz".into(),
            headers: vec![],
            body: Bytes::new(),
        };
        s1.send_frame(
            &MuxFrame { kind: MuxKind::HttpReq, seq: 0, ack: echo1.seq, payload: hreq.encode().unwrap() }
                .encode()
                .unwrap(),
        )
        .await
        .unwrap();
        let hresp_mux = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
        let hresp = TunneledHttpResponse::decode(hresp_mux.payload).unwrap();
        assert_eq!(hresp.req_id, 3);
        assert_eq!(hresp.status, 200);
        assert_eq!(hresp.body.as_ref(), b"ok\n");

        // 4. Simulate blackout + bridge block! Fail over directly to origin stealth port & resume mid-stream!
        drop(s1);
        tokio::time::sleep(Duration::from_millis(50)).await;
        let tcp2 = TcpStream::connect(origin_addr).await.unwrap();
        let mut s2 = client_handshake(
            tcp2,
            &RealityClientConfig {
                cover_sni: "origin-cover.example".into(),
                bridge_public_key: origin_pk,
                short_id: [0xaa, 0xbb, 0xcc, 0xdd],
                flags: FLAG_BUCKET_PADDING,
                resume_hint: origin_session_id[..6].try_into().unwrap(),
                bucket_padding: true,
            },
            now_unix_s(),
        )
        .await
        .unwrap();
        s2.send_frame(&MuxFrame::resume_req(origin_session_id, echo1.seq).encode().unwrap()).await.unwrap();
        let rresp = MuxFrame::decode(s2.recv_frame().await.unwrap().unwrap()).unwrap();
        let (accepted, server_rx) = rresp.parse_resume_resp().unwrap();
        assert!(accepted, "session must seamlessly resume even after failing over to a different bridge hop!");
        assert_eq!(server_rx, 1);
        drop(s2);

        // 5. Direct blackout resume on origin_addr with exact origin-assigned session_id!
        let origin_client_cfg = RealityClientConfig {
            cover_sni: "origin-cover.example".into(),
            bridge_public_key: origin_pk,
            short_id: [0xaa, 0xbb, 0xcc, 0xdd],
            flags: FLAG_BUCKET_PADDING,
            resume_hint: [0; 6],
            bucket_padding: true,
        };
        let t3 = TcpStream::connect(origin_addr).await.unwrap();
        let mut s3 = client_handshake(t3, &origin_client_cfg, now_unix_s()).await.unwrap();
        let sid3 = s3.session_id;
        s3.send_frame(&open.encode().unwrap()).await.unwrap();
        let _ = s3.recv_frame().await.unwrap().unwrap();
        s3.send_frame(&msg1.encode().unwrap()).await.unwrap();
        let e3 = MuxFrame::decode(s3.recv_frame().await.unwrap().unwrap()).unwrap();
        assert_eq!(e3.seq, 1);
        drop(s3); // Blackout!
        tokio::time::sleep(Duration::from_millis(50)).await;

        let t4 = TcpStream::connect(origin_addr).await.unwrap();
        let mut s4 = client_handshake(t4, &origin_client_cfg, now_unix_s()).await.unwrap();
        // Client tells server it hasn't acked seq 1 yet (last_rx=0) -> server must replay seq 1!
        s4.send_frame(&MuxFrame::resume_req(sid3, 0).encode().unwrap()).await.unwrap();
        let rr4 = MuxFrame::decode(s4.recv_frame().await.unwrap().unwrap()).unwrap();
        let (accepted, server_last_rx) = rr4.parse_resume_resp().unwrap();
        assert!(accepted, "session must resume after blackout");
        assert_eq!(server_last_rx, 1);
        let replayed = MuxFrame::decode(s4.recv_frame().await.unwrap().unwrap()).unwrap();
        assert_eq!(replayed.kind, MuxKind::RelayData);
        assert_eq!(replayed.seq, 1);
        assert_eq!(replayed.payload.as_ref(), b"\x00\x00\x00\x05hello");
        drop(s4);

        let _ = stop_tx.send(true);
        let _ = tokio::time::timeout(Duration::from_secs(2), origin_task).await;
        let _ = tokio::time::timeout(Duration::from_secs(2), bridge_task).await;
    }
}
