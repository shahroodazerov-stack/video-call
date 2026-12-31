//! The TCP side of the gateway: a TLS 1.3 listener serving HTTP/1.1 (+ WebSocket upgrades) and HTTP/2 from one
//! port, with connection admission, handshake/header timeouts and graceful shutdown.
//!
//! Resource posture (one small server, tens of thousands of mostly idle phones):
//! * no task per idle *request*: hyper parks idle keep-alive connections without allocating;
//! * HTTP/2 flow-control windows are kept small (a relay stream carries kilobytes, not megabytes), which bounds
//!   the buffers a slow reader can pin;
//! * admission is a semaphore: past `max_connections` new connections wait in the kernel backlog instead of
//!   consuming memory; past its network's share (`per_network`) a connection is closed at once, so one host
//!   cannot hold every slot;
//! * initial TLS input has a hard deadline. A shared pool bounds additional time for a delayed
//!   TLS flight and for request headers after a demonstrably slow negotiation.

use aether_core::http::{RemoteAddr, Request, Response, boxed};
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper_util::rt::{TokioExecutor, TokioIo, TokioTimer};
use hyper_util::server::conn::auto;
use hyper_util::server::graceful::GracefulShutdown;
use std::convert::Infallible;
use std::future::Future;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::io::ReadBuf;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, watch};
use tokio_rustls::TlsAcceptor;

/// Tunables of the TCP listener.
#[derive(Debug, Clone)]
pub struct Limits {
    /// Concurrent connections admitted (HTTP/1.1, HTTP/2 and upgraded WebSockets together).
    pub max_connections: usize,
    /// Deadline for the TLS handshake and the first request's headers.
    pub header_timeout: Duration,
    /// On the opt-in dual transport listener, reserve a few slots for late first flights.
    pub delayed_hello: bool,
    /// HTTP/2 concurrent streams per connection (a relay session holds one long-lived stream).
    pub h2_max_streams: u32,
    /// HTTP/2 per-stream receive window.
    pub h2_stream_window: u32,
    /// HTTP/2 per-connection receive window.
    pub h2_conn_window: u32,
    /// HTTP/2 PING interval used to detect dead peers (and keep NAT bindings open).
    pub h2_keepalive: Duration,
    /// HTTP/1.1 per-connection maximum buffer size.
    pub http1_max_buf: usize,
    /// HTTP/2 per-connection maximum send buffer size.
    pub h2_max_send_buf: usize,
    /// Per-connection rustls plaintext/ciphertext buffer cap (`set_buffer_limit`).
    pub tls_buffer_limit: Option<usize>,
    /// Optional kernel TCP `SO_RCVBUF`/`SO_SNDBUF` clamp for micro/edge profiles.
    pub socket_buf_bytes: Option<usize>,
    /// Optional `Alt-Svc` value advertising HTTP/3.
    pub alt_svc: Option<http::HeaderValue>,
    /// Connections one network may hold (shared with the QUIC listener, so both transports count together).
    pub per_network: Arc<crate::peers::PeerLimit>,
    /// Connection counters (shared with `/metrics`).
    pub gauge: Arc<crate::metrics::ConnGauge>,
    /// Live peer connection registry (shared with the local operator dashboard).
    pub peers: Option<Arc<crate::telemetry::PeerRegistry>>,
    /// A private gateway relays calls on this port too: a TLS stream that opens with STUN goes to the relay.
    pub turn: Option<aether_turn::TurnHandle>,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            max_connections: 100_000,
            per_network: crate::peers::PeerLimit::new(crate::peers::DEFAULT_PER_NETWORK),
            header_timeout: Duration::from_secs(30),
            delayed_hello: false,
            h2_max_streams: 256,
            h2_stream_window: 256 << 10,
            h2_conn_window: 1 << 20,
            h2_keepalive: Duration::from_secs(30),
            http1_max_buf: 64 << 10,
            h2_max_send_buf: 64 << 10,
            tls_buffer_limit: None,
            socket_buf_bytes: None,
            alt_svc: None,
            gauge: Arc::default(),
            peers: None,
            turn: None,
        }
    }
}

impl Limits {
    /// Ultra-lean buffer & flow-control windows for `AETHER_PROFILE=micro` (128–512 MiB VPS nodes).
    pub fn micro() -> Self {
        Limits {
            h2_max_streams: 32,
            h2_stream_window: 32 << 10,
            h2_conn_window: 128 << 10,
            http1_max_buf: 16 << 10,
            h2_max_send_buf: 16 << 10,
            tls_buffer_limit: Some(8 << 10),
            socket_buf_bytes: Some(16 << 10),
            ..Self::default()
        }
    }
}

/// Request handler shared by every connection.
pub trait Handler: Send + Sync + 'static {
    /// Answers one request.
    fn handle(&self, req: Request) -> impl Future<Output = Response> + Send;
}

/// Binds `addr` with SO_REUSEADDR and a deep backlog.
/// The IPv6 wildcard (`:port`, dual-stack) falls back to `0.0.0.0` on hosts with IPv6 disabled.
pub fn bind(addr: SocketAddr) -> std::io::Result<TcpListener> {
    match bind_exact(addr) {
        Err(e) if addr.ip().is_unspecified() && addr.is_ipv6() && e.raw_os_error() == Some(libc_eafnosupport()) => {
            bind_exact(SocketAddr::from(([0, 0, 0, 0], addr.port())))
        }
        r => r,
    }
}

/// `EAFNOSUPPORT` on Linux.
const fn libc_eafnosupport() -> i32 {
    97
}

fn bind_exact(addr: SocketAddr) -> std::io::Result<TcpListener> {
    let socket = if addr.is_ipv4() { tokio::net::TcpSocket::new_v4()? } else { tokio::net::TcpSocket::new_v6()? };
    socket.set_reuseaddr(true)?;
    socket.set_nodelay(true)?;
    socket.bind(addr)?;
    socket.listen(4096)
}

/// Serves TLS connections from `listener` until `shutdown` flips to true, then drains in-flight connections for
/// at most `drain`.
pub async fn serve<H: Handler>(
    listener: TcpListener,
    acceptor: TlsAcceptor,
    handler: Arc<H>,
    limits: Limits,
    mut shutdown: watch::Receiver<bool>,
    drain: Duration,
) {
    let permits = Arc::new(Semaphore::new(limits.max_connections));
    let slow_flights = Arc::new(Semaphore::new((limits.max_connections / 64).min(8)));
    let graceful = GracefulShutdown::new();
    let limits = Arc::new(limits);
    let mut builder = auto::Builder::new(TokioExecutor::new());
    builder
        .http1()
        .timer(TokioTimer::new())
        .header_read_timeout(limits.header_timeout)
        .keep_alive(true)
        .max_buf_size(limits.http1_max_buf);
    builder
        .http2()
        .timer(TokioTimer::new())
        .max_concurrent_streams(limits.h2_max_streams)
        .initial_stream_window_size(limits.h2_stream_window)
        .initial_connection_window_size(limits.h2_conn_window)
        .adaptive_window(false)
        .max_frame_size(16 << 10)
        .max_send_buf_size(limits.h2_max_send_buf)
        .max_header_list_size(16 << 10)
        .keep_alive_interval(Some(limits.h2_keepalive))
        .keep_alive_timeout(Duration::from_secs(20));
    let builder = Arc::new(builder);
    loop {
        let permit = tokio::select! {
            p = permits.clone().acquire_owned() => match p { Ok(p) => p, Err(_) => break },
            _ = shutdown.changed() => break,
        };
        let (tcp, peer) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    // EMFILE/ENFILE or a transient network error: back off briefly instead of spinning.
                    tokio::time::sleep(Duration::from_millis(20)).await;
                    continue;
                }
            },
            _ = shutdown.changed() => break,
        };
        let Some(slot) = limits.per_network.admit(peer.ip()) else {
            limits.gauge.refused_network();
            continue;
        };
        let _ = tcp.set_nodelay(true);
        aether_stealth::tune_socket_buffers(&tcp, limits.socket_buf_bytes);
        let acceptor = acceptor.clone();
        let handler = handler.clone();
        let limits = limits.clone();
        let builder = builder.clone();
        let watcher = graceful.watcher();
        let open = limits.gauge.open();
        let peer_handle = limits.peers.as_ref().map(|reg| reg.register(peer, "tcp"));
        let slow_flights = slow_flights.clone();
        let mut stopping = shutdown.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _slot = slot;
            let _open = open;
            let began = tokio::time::Instant::now();
            observe(b"accepted");
            let negotiated = tokio::select! {
                result = handshake(&acceptor, tcp, limits.header_timeout, &slow_flights, limits.delayed_hello) => result,
                _ = stopping.changed() => return,
                () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => return,
            };

            let Some(mut tls) = negotiated else {
                observe(b"failed");
                limits.gauge.handshake_failed();
                return;
            };
            if let Some(limit) = limits.tls_buffer_limit {
                tls.get_mut().1.set_buffer_limit(Some(limit));
            }
            // hyper's header timeout covers HTTP/1.1 only: an HTTP/2 peer that sends its preface and then nothing but
            // PING replies would hold its slot for ever.
            observe(b"negotiated");
            #[cfg(all(feature = "software-observer", target_os = "linux"))]
            {
                let connection = tls.get_ref().1;
                observe(match connection.handshake_kind() {
                    Some(rustls::HandshakeKind::Resumed) => b"resumed",
                    Some(rustls::HandshakeKind::FullWithHelloRetryRequest) => b"full_retry",
                    _ => b"full",
                });
                if let Some(group) = connection.negotiated_key_exchange_group() {
                    observe(match group.name() {
                        rustls::NamedGroup::X25519 => b"x25519",
                        rustls::NamedGroup::secp256r1 => b"p256",
                        rustls::NamedGroup::secp384r1 => b"p384",
                        _ => b"other_group",
                    });
                }
            }
            // Only completed slow handshakes qualify. Never wait for an extra slot. Hold
            // it while hyper owns the extended HTTP/1 header timer, including keep-alive.
            // A WebSocket upgrade detaches the authenticated stream from hyper.
            let (first_deadline, _header_slot) = header_budget(limits.header_timeout, began.elapsed(), &slow_flights);
            if tls.get_ref().1.alpn_protocol() == Some(crate::direct::ALPN) {
                // Use bounded thin-stream retries on this Linux gateway socket. The kernel
                // decides per flight. Keep ordinary TLS and HTTP sockets unchanged.
                #[cfg(target_os = "linux")]
                let _ = socket2::SockRef::from(tls.get_ref().0).set_tcp_thin_linear_timeouts(true);
                tokio::select! {
                    _ = crate::direct::serve(tls, &*handler, peer, first_deadline, _header_slot) => {},
                    _ = stopping.changed() => {},
                    () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {},
                }
                return;
            }
            // STUN starts with two zero bits; an HTTP request or preface starts with a letter. WebRTC sends no
            // ALPN, but neither does a scanner, so the first byte decides.
            let mut tls = Prefixed::new(tls);
            if let Some(turn) = &limits.turn
                && tls.inner.get_ref().1.alpn_protocol().is_none()
            {
                match tokio::time::timeout(first_deadline, tls.peek()).await {
                    Ok(Some(first)) if first < 0x40 => {
                        let local = tls.inner.get_ref().0.local_addr();
                        if let Ok(local) = local {
                            turn.serve_stream(tls, peer, local, true, stopping).await;
                        }
                        return;
                    }
                    Ok(Some(_)) => {}
                    _ => return,
                }
            }
            drop(stopping);
            let mut builder = builder;
            if first_deadline > limits.header_timeout {
                observe(b"delayed_headers");
                Arc::make_mut(&mut builder).http1().header_read_timeout(first_deadline);
            }
            let requested = Arc::new(AtomicBool::new(false));
            let seen = requested.clone();
            let service = service_fn(move |req: hyper::Request<Incoming>| {
                #[cfg(all(feature = "software-observer", target_os = "linux"))]
                if !seen.load(Ordering::Relaxed) {
                    observe(b"headers");
                    observe(match req.uri().path() {
                        "/healthz" => b"health",
                        "/v1/devices/self/push" => b"push",
                        "/v1/relay/ws" => b"ws",
                        "/v1/relay/stream" => b"stream",
                        _ => b"other_request",
                    });
                }
                seen.store(true, Ordering::Relaxed);
                let handler = handler.clone();
                let limits = limits.clone();
                async move {
                    let mut req = req.map(boxed);
                    req.extensions_mut().insert(RemoteAddr(peer));
                    if limits.delayed_hello
                        && first_deadline > limits.header_timeout
                        && req.uri().path() == "/v1/relay/ws"
                    {
                        req.extensions_mut().insert(aether_core::http::DelayedRelayHandshake);
                    }
                    let mut resp = handler.handle(req).await;
                    if let Some(v) = &limits.alt_svc {
                        resp.headers_mut().insert(http::header::ALT_SVC, v.clone());
                    }
                    Ok::<_, Infallible>(resp)
                }
            });
            let conn = builder.serve_connection_with_upgrades(TokioIo::new(tls), service);
            let conn = watcher.watch(conn.into_owned());
            tokio::pin!(conn);
            tokio::select! {
                _ = &mut conn => return,
                () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => return,
                () = tokio::time::sleep(first_deadline) => {}
            }
            if requested.load(Ordering::Relaxed) {
                tokio::select! {
                    _ = conn => {}
                    () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {}
                }
            }
        });
    }
    drop(listener);
    let _ = tokio::time::timeout(drain, graceful.shutdown()).await;
}

/// A stream whose first byte can be looked at before someone else reads it.
struct Prefixed<S> {
    inner: S,
    first: Option<u8>,
}

impl<S: tokio::io::AsyncRead + Unpin> Prefixed<S> {
    fn new(inner: S) -> Self {
        Prefixed { inner, first: None }
    }

    async fn peek(&mut self) -> Option<u8> {
        use tokio::io::AsyncReadExt as _;
        if self.first.is_none() {
            self.first = self.inner.read_u8().await.ok();
        }
        self.first
    }
}

impl<S: tokio::io::AsyncRead + Unpin> tokio::io::AsyncRead for Prefixed<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<std::io::Result<()>> {
        if buf.remaining() > 0
            && let Some(first) = self.first.take()
        {
            buf.put_slice(&[first]);
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

impl<S: tokio::io::AsyncWrite + Unpin> tokio::io::AsyncWrite for Prefixed<S> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<std::io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

fn header_budget(
    normal: Duration,
    elapsed: Duration,
    pool: &Semaphore,
) -> (Duration, Option<tokio::sync::SemaphorePermit<'_>>) {
    let limit = normal.saturating_mul(5).min(Duration::from_secs(150));
    if elapsed > normal
        && limit > normal
        && let Ok(slot) = pool.try_acquire()
    {
        return (limit, Some(slot));
    }
    (normal, None)
}

/// Payload-free aggregate timings on disposable Linux runners. No client address or connection ID.
#[cfg(all(feature = "software-observer", target_os = "linux"))]
pub(crate) fn observe(stage: &'static [u8]) {
    if let Some(path) = std::env::var_os("S320_OBSERVER")
        && let Ok(socket) = std::os::unix::net::UnixDatagram::unbound()
        && socket.set_nonblocking(true).is_ok()
    {
        let _ = socket.send_to(stage, path);
    }
}

#[cfg(not(all(feature = "software-observer", target_os = "linux")))]
pub(crate) fn observe(_: &'static [u8]) {}

/// Limit post-handshake traffic on a slow TCP path. Keep the configured ticket
/// service and lifetime, and never enable tickets on a listener that disabled them.
fn flight_config(acceptor: &TlsAcceptor, delayed: bool) -> Arc<rustls::ServerConfig> {
    let mut config = acceptor.config().clone();
    if delayed && config.send_tls13_tickets > 0 {
        // Honor an explicit RFC 9149 zero request. Other clients retain one
        // usable ticket on a slow flight, bounded by the operator policy.
        let slow = Arc::make_mut(&mut config);
        slow.send_tls13_tickets = 1;
        slow.max_tls13_tickets = 1;
    }
    config
}

async fn handshake(
    acceptor: &TlsAcceptor,
    mut tcp: TcpStream,
    timeout: Duration,
    slow_flights: &Semaphore,
    allow_late_hello: bool,
) -> Option<tokio_rustls::server::TlsStream<TcpStream>> {
    use tokio::time::{Instant, timeout_at};

    let start = Instant::now();
    let deadline = start + timeout;
    let started_tls = std::sync::atomic::AtomicBool::new(false);
    let progress = &started_tls;
    let hello = async move {
        if !starts_with_tls(&mut tcp).await {
            return None;
        }
        progress.store(true, std::sync::atomic::Ordering::Relaxed);
        tokio_rustls::LazyConfigAcceptor::new(rustls::server::Acceptor::default(), tcp).await.ok()
    };
    tokio::pin!(hello);
    // Preserve the in-progress parser. Never queue for admission, allocate additional
    // connections or reset the absolute handshake cutoff after a late ClientHello.
    let accepted = match timeout_at(deadline, &mut hello).await {
        Ok(accepted) => accepted?,
        Err(_) if allow_late_hello => {
            let _slot = slow_flights.try_acquire().ok()?;
            observe(b"late_hello");
            let extra = timeout.saturating_mul(3).min(Duration::from_secs(90));
            match timeout_at(deadline + extra, &mut hello).await {
                Ok(result) => result?,
                Err(_) if started_tls.load(std::sync::atomic::Ordering::Relaxed) => {
                    // A fragmented hybrid ClientHello may span multiple slow flights.
                    // Retain the same admission permit and absolute time origin.
                    let grace = timeout.saturating_mul(7).min(Duration::from_secs(210));
                    timeout_at(deadline + grace, hello).await.ok()??
                }
                Err(_) => return None,
            }
        }
        Err(_) => return None,
    };
    observe(b"hello");
    let delayed = start.elapsed() >= timeout / 4;
    let mut flight = accepted.into_stream(flight_config(acceptor, delayed));
    match timeout_at(deadline, &mut flight).await {
        Ok(result) => result.ok(),
        Err(_) if delayed => {
            // A complete, late ClientHello indicates progress. Retain the original
            // connection and network slots. Never queue for an extension or renew it.
            let _slot = slow_flights.try_acquire().ok()?;
            observe(b"extended");
            // A delayed negotiation may need another flight before certificate validation.
            // Only the opt-in listener can wait up to seven minutes in total.
            let grace = if allow_late_hello {
                timeout.saturating_mul(13).min(Duration::from_secs(390))
            } else {
                timeout.saturating_mul(7).min(Duration::from_secs(210))
            };
            timeout_at(deadline + grace, flight).await.ok()?.ok()
        }
        Err(_) => None,
    }
}

/// The plaintext answer Go's `net/http` gives an HTTP request sent to its TLS port.
const PLAIN_HTTP_REPLY: &[u8] = b"HTTP/1.0 400 Bad Request\r\n\r\nClient sent an HTTP request to an HTTPS server.\n";

/// Whether the connection opens with a TLS handshake record. A plaintext HTTP request is answered with Go's fixed
/// 400 (its `looksLikeHTTP` prefixes); anything else is closed without a reply.
async fn starts_with_tls(tcp: &mut TcpStream) -> bool {
    use tokio::io::AsyncWriteExt;
    let mut head = [0u8; 5];
    let mut n = 0;
    // A peek can return fewer bytes than were sent; a TLS record type is decided by the first byte alone.
    while n < head.len() {
        n = match tcp.peek(&mut head).await {
            Ok(0) | Err(_) => return false,
            Ok(n) => n,
        };
        if head[0] == 0x16 {
            return true;
        }
        if n < head.len() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }
    if matches!(&head, b"GET /" | b"HEAD " | b"POST " | b"PUT /" | b"OPTIO") {
        let _ = tcp.write_all(PLAIN_HTTP_REPLY).await;
        let _ = tcp.shutdown().await;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn plaintext_http_gets_go_reply() {
        let listener = bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = listener.local_addr().unwrap();
        let client = tokio::spawn(async move {
            let mut c = TcpStream::connect(addr).await.unwrap();
            c.write_all(b"GET /healthz HTTP/1.1\r\nHost: x\r\n\r\n").await.unwrap();
            let mut out = Vec::new();
            c.read_to_end(&mut out).await.unwrap();
            out
        });
        let (mut tcp, _) = listener.accept().await.unwrap();
        assert!(!starts_with_tls(&mut tcp).await);
        drop(tcp);
        assert_eq!(client.await.unwrap(), PLAIN_HTTP_REPLY);
    }

    #[tokio::test]
    async fn tls_record_is_accepted() {
        let listener = bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = listener.local_addr().unwrap();
        let _client = tokio::spawn(async move {
            let mut c = TcpStream::connect(addr).await.unwrap();
            c.write_all(&[0x16, 0x03, 0x01, 0x00, 0x10]).await.unwrap();
            tokio::time::sleep(Duration::from_millis(200)).await;
        });
        let (mut tcp, _) = listener.accept().await.unwrap();
        assert!(starts_with_tls(&mut tcp).await);
    }

    #[tokio::test]
    async fn a_silent_peer_gets_no_extra_flight_time() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let tls = crate::tls::server_config(&id, &[b"http/1.1"]).unwrap();
        let listener = bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (tcp, _) = listener.accept().await.unwrap();
        client.write_all(&[0x16]).await.unwrap();
        let pool = Semaphore::new(1);
        let acceptor = TlsAcceptor::from(tls);
        let stalled = handshake(&acceptor, tcp, Duration::from_millis(100), &pool, false);
        assert!(tokio::time::timeout(Duration::from_millis(400), stalled).await.unwrap().is_none());
        assert_eq!(pool.available_permits(), 1);
    }

    #[test]
    fn delayed_flight_limits_extra_tickets_without_mutating_shared_configuration() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let mut config = crate::tls::server_config(&id, &[b"http/1.1"]).unwrap();
        let acceptor = TlsAcceptor::from(config.clone());
        assert_eq!(flight_config(&acceptor, true).send_tls13_tickets, 1);
        assert_eq!(flight_config(&acceptor, true).max_tls13_tickets, 1);
        assert!(Arc::ptr_eq(&flight_config(&acceptor, false), &config));
        assert_eq!(config.send_tls13_tickets, 2);
        Arc::make_mut(&mut config).send_tls13_tickets = 0;
        let disabled = TlsAcceptor::from(config);
        assert_eq!(flight_config(&disabled, true).send_tls13_tickets, 0);
        assert_eq!(flight_config(&disabled, true).max_tls13_tickets, 0);
    }

    #[tokio::test]
    async fn a_delayed_tls_flight_can_finish_with_a_spare_slot() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let tls = crate::tls::server_config(&id, &[b"http/1.1"]).unwrap();
        let mut roots = rustls::RootCertStore::empty();
        roots.add(id.certificate().current().cert[0].clone()).unwrap();
        let client = rustls::ClientConfig::builder_with_provider(Arc::new(rustls_graviola::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let connector = tokio_rustls::TlsConnector::from(Arc::new(client));
        let acceptor = TlsAcceptor::from(tls);
        for (slots, late) in [(0, false), (1, false), (0, true), (1, true)] {
            let listener = bind("127.0.0.1:0".parse().unwrap()).unwrap();
            let tcp = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (server, _) = listener.accept().await.unwrap();
            let (client, pipe) = tokio::io::duplex(16384);
            // Delay the two directions independently, retaining ordinary certificate validation.
            let (mut inbound, mut outbound) = tcp.into_split();
            let (mut from_client, mut to_client) = tokio::io::split(pipe);
            let forward = tokio::spawn(async move {
                tokio::time::sleep(Duration::from_millis(if late { 750 } else { 250 })).await;
                if late {
                    let mut first = [0; 32];
                    if from_client.read_exact(&mut first).await.is_err() || outbound.write_all(&first).await.is_err() {
                        return;
                    }
                    tokio::time::sleep(Duration::from_millis(1500)).await;
                }
                let _ = tokio::io::copy(&mut from_client, &mut outbound).await;
            });
            let reverse = tokio::spawn(async move {
                tokio::time::sleep(Duration::from_millis(2800)).await;
                let _ = tokio::io::copy(&mut inbound, &mut to_client).await;
            });
            let name = rustls::pki_types::ServerName::try_from("localhost").unwrap();
            let attempt = tokio::spawn(connector.connect(name, client));
            let pool = Semaphore::new(slots);
            let result = handshake(&acceptor, server, Duration::from_millis(500), &pool, late).await;
            assert_eq!(result.is_some(), slots == 1);
            assert_eq!(pool.available_permits(), slots);
            forward.abort();
            reverse.abort();
            attempt.abort();
        }
    }

    #[test]
    fn extended_headers_share_admission_and_keep_a_hard_limit() {
        let pool = Semaphore::new(1);
        let normal = Duration::from_secs(30);
        assert_eq!(header_budget(normal, normal, &pool).0, normal);
        let (limit, slot) = header_budget(normal, normal * 3, &pool);
        assert_eq!(limit, Duration::from_secs(150));
        assert_eq!(pool.available_permits(), 0);
        assert_eq!(header_budget(normal, normal * 4, &pool).0, normal);
        drop(slot);
        assert_eq!(pool.available_permits(), 1);
        assert_eq!(header_budget(normal * 2, normal * 5, &pool).0, limit);
    }

    struct Ok200;

    impl Handler for Ok200 {
        async fn handle(&self, _req: Request) -> Response {
            aether_core::http::status(http::StatusCode::OK)
        }
    }

    /// A client that finishes the handshake and never completes a request must not keep its slot: neither silent,
    /// nor after only the HTTP/2 preface.
    #[tokio::test]
    async fn a_connection_without_a_request_is_closed() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let tls = crate::tls::server_config(&id, &[b"h2", b"http/1.1"]).unwrap();
        let listener = bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = listener.local_addr().unwrap();
        let limits = Limits { header_timeout: Duration::from_millis(300), ..Limits::default() };
        let (_stop_tx, stop_rx) = watch::channel(false);
        tokio::spawn(serve(listener, TlsAcceptor::from(tls), Arc::new(Ok200), limits, stop_rx, Duration::ZERO));
        let mut roots = rustls::RootCertStore::empty();
        roots.add(id.certificate().current().cert[0].clone()).unwrap();
        let client = rustls::ClientConfig::builder_with_provider(Arc::new(rustls_graviola::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        let connector = tokio_rustls::TlsConnector::from(Arc::new(client));
        // An empty SETTINGS frame follows the 24-byte preface.
        let preface: &[u8] = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n\0\0\0\x04\0\0\0\0\0";
        for sent in [&b""[..], preface] {
            let tcp = TcpStream::connect(addr).await.unwrap();
            let name = rustls::pki_types::ServerName::try_from("localhost").unwrap();
            let mut c = connector.connect(name, tcp).await.unwrap();
            c.write_all(sent).await.unwrap();
            let mut out = Vec::new();
            let closed = tokio::time::timeout(Duration::from_secs(5), c.read_to_end(&mut out)).await;
            assert!(closed.is_ok(), "still open after sending {} bytes", sent.len());
        }
    }

    #[tokio::test]
    async fn peeking_keeps_the_first_byte() {
        let mut stream = Prefixed::new(&b"\x00\x01rest"[..]);
        assert_eq!(stream.peek().await, Some(0));
        assert_eq!(stream.peek().await, Some(0));
        let mut all = Vec::new();
        stream.read_to_end(&mut all).await.unwrap();
        assert_eq!(all, b"\x00\x01rest");
    }
}
